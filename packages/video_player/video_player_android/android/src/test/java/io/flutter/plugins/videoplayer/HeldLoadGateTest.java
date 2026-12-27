// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.robolectric.Shadows.shadowOf;

import android.net.Uri;
import android.os.Looper;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.datasource.ByteArrayDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import androidx.media3.exoplayer.ExoPlayer;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public final class HeldLoadGateTest {
  private static final String LEFT = "https://cdn.example/left.m3u8";
  private static final String PLAYING = "https://cdn.example/playing.m3u8";

  private final ExecutorService executor = Executors.newSingleThreadExecutor();

  @After
  public void tearDown() {
    executor.shutdownNow();
    NetworkPriority.setForegroundStarvedForTest(false);
    NetworkPriority.setStarvedUrlForTest(null);
  }

  /** Unregisters {@code player} and lets the sampler see no players and stop, for the next test. */
  private static void unregister(ExoPlayer player) {
    NetworkPriority.unregister(player);
    shadowOf(Looper.getMainLooper())
        .idleFor(NetworkPriority.SAMPLE_INTERVAL_MS, TimeUnit.MILLISECONDS);
  }

  private static void playingVideoStarved() {
    NetworkPriority.setForegroundStarvedForTest(true);
    NetworkPriority.setStarvedUrlForTest(PLAYING);
  }

  @Test
  public void aVideoNotLeftReadsAtOnce() throws Exception {
    playingVideoStarved();
    assertEquals(0, new HeldLoadGate().await(LEFT));
  }

  @Test
  public void aLeftVideoReadsAtOnceWhileThePlayingOneHasBuffer() throws Exception {
    HeldLoadGate gate = new HeldLoadGate();
    gate.setHeld(true);
    assertEquals(0, gate.await(LEFT));
  }

  @Test
  public void aLeftVideoReadsAtOnceWhenTheStarvedVideoIsItself() throws Exception {
    // The same video in another player waits for this one's segment (the cache locks it).
    HeldLoadGate gate = new HeldLoadGate();
    gate.setHeld(true);
    NetworkPriority.setForegroundStarvedForTest(true);
    NetworkPriority.setStarvedUrlForTest(LEFT);
    assertEquals(0, gate.await(LEFT));
  }

  @Test
  public void aLeftVideoWaitsUntilPlayedAgain() throws Exception {
    HeldLoadGate gate = new HeldLoadGate();
    gate.setHeld(true);
    playingVideoStarved();
    Future<Long> waited = executor.submit(() -> gate.await(LEFT));
    Thread.sleep(200);
    assertFalse(waited.isDone());
    long clearedAt = System.nanoTime();
    gate.setHeld(false);
    assertTrue(waited.get(1, TimeUnit.SECONDS) >= 200);
    // Woken at once: the next look (every 150 ms from the start) would come ~100 ms later.
    assertTrue((System.nanoTime() - clearedAt) / 1_000_000L < 50);
  }

  @Test
  public void aLeftVideoWaitsUntilThePlayingOneHasBuffer() throws Exception {
    HeldLoadGate gate = new HeldLoadGate();
    gate.setHeld(true);
    playingVideoStarved();
    Future<Long> waited = executor.submit(() -> gate.await(LEFT));
    Thread.sleep(300);
    assertFalse(waited.isDone());
    NetworkPriority.setForegroundStarvedForTest(false);
    assertTrue(
        waited.get(NetworkPriority.SAMPLE_INTERVAL_MS + 500, TimeUnit.MILLISECONDS) >= 300);
  }

  @Test
  public void readsPassThroughAndALeftVideosReadWaits() throws Exception {
    byte[] bytes = {1, 2, 3, 4};
    HeldLoadGate gate = new HeldLoadGate();
    DataSource source =
        gate.wrap(() -> new ByteArrayDataSource(bytes), LEFT).createDataSource();
    source.open(new DataSpec(Uri.parse(LEFT)));
    byte[] read = new byte[2];
    assertEquals(2, source.read(read, 0, 2));
    assertArrayEquals(new byte[] {1, 2}, read);

    gate.setHeld(true);
    playingVideoStarved();
    Future<Integer> next = executor.submit(() -> source.read(read, 0, 2));
    Thread.sleep(300);
    assertFalse(next.isDone());
    gate.setHeld(false);
    assertEquals(2, (int) next.get(1, TimeUnit.SECONDS));
    assertArrayEquals(new byte[] {3, 4}, read);
    source.close();
  }

  /**
   * Serves {@code bytes} from any position, as a download or from the cache, noting where each open
   * started and each close.
   */
  private static final class RecordingSource implements DataSource {
    final List<Long> openedAt = new CopyOnWriteArrayList<>();
    volatile int closes;
    private final ByteArrayDataSource bytes;
    private final boolean isNetwork;
    private TransferListener listener;
    private DataSpec dataSpec;

    RecordingSource(byte[] bytes) {
      this(bytes, /* isNetwork= */ true);
    }

    RecordingSource(byte[] bytes, boolean isNetwork) {
      this.bytes = new ByteArrayDataSource(bytes);
      this.isNetwork = isNetwork;
    }

    @Override
    public void addTransferListener(TransferListener transferListener) {
      listener = transferListener;
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
      openedAt.add(dataSpec.position);
      this.dataSpec = dataSpec;
      long length = bytes.open(dataSpec);
      listener.onTransferStart(this, dataSpec, isNetwork);
      return length;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) {
      return bytes.read(buffer, offset, length);
    }

    @Override
    public Uri getUri() {
      return bytes.getUri();
    }

    @Override
    public void close() {
      closes++;
      bytes.close();
      listener.onTransferEnd(this, dataSpec, isNetwork);
    }
  }

  /** {@code gate}'s data source over {@code upstream}, opened and read 2 bytes into. */
  private static DataSource openAndReadTwo(HeldLoadGate gate, RecordingSource upstream, int flags)
      throws IOException {
    DataSource source = gate.wrap(() -> upstream, LEFT).createDataSource();
    source.open(new DataSpec.Builder().setUri(Uri.parse(LEFT)).setFlags(flags).build());
    assertEquals(2, source.read(new byte[2], 0, 2));
    return source;
  }

  @Test
  public void aLeftVideosDownloadClosesAndGoesOnWhereItStoppedWhenTheUserComesBack()
      throws Exception {
    HeldLoadGate gate = new HeldLoadGate();
    RecordingSource upstream = new RecordingSource(new byte[] {1, 2, 3, 4});
    DataSource source = openAndReadTwo(gate, upstream, 0);

    gate.leave();
    byte[] read = new byte[2];
    Future<Integer> next = executor.submit(() -> source.read(read, 0, 2));
    Thread.sleep(200);
    assertFalse(next.isDone());
    assertEquals(1, upstream.closes);

    gate.setHeld(false);
    assertEquals(2, (int) next.get(1, TimeUnit.SECONDS));
    assertArrayEquals(new byte[] {3, 4}, read);
    assertEquals(Arrays.asList(0L, 2L), upstream.openedAt);
    source.close();
  }

  @Test
  public void aLeftVideoStillReadsWhatTheCacheHolds() throws Exception {
    HeldLoadGate gate = new HeldLoadGate();
    RecordingSource cache = new RecordingSource(new byte[] {1, 2, 3, 4}, /* isNetwork= */ false);
    DataSource source = openAndReadTwo(gate, cache, 0);

    gate.leave();
    byte[] read = new byte[2];
    Future<Integer> next = executor.submit(() -> source.read(read, 0, 2));
    assertEquals(2, (int) next.get(1, TimeUnit.SECONDS));
    assertArrayEquals(new byte[] {3, 4}, read);
    assertEquals(0, cache.closes);
  }

  @Test
  public void aLeftVideosReadEndsOnceThePlayerHasAnotherVideo() throws Exception {
    HeldLoadGate gate = new HeldLoadGate();
    RecordingSource upstream = new RecordingSource(new byte[] {1, 2, 3, 4});
    DataSource source = openAndReadTwo(gate, upstream, 0);

    gate.leave();
    Future<Integer> next = executor.submit(() -> source.read(new byte[2], 0, 2));
    Thread.sleep(200);
    gate.nextVideo();
    gate.setHeld(false);
    ExecutionException error =
        assertThrows(ExecutionException.class, () -> next.get(1, TimeUnit.SECONDS));
    assertTrue(error.getCause() instanceof IOException);
    assertEquals(Collections.singletonList(0L), upstream.openedAt);
  }

  @Test
  public void aLeftVideosReadEndsWhenThePlayerStops() throws Exception {
    HeldLoadGate gate = new HeldLoadGate();
    RecordingSource upstream = new RecordingSource(new byte[] {1, 2, 3, 4});
    DataSource source = openAndReadTwo(gate, upstream, 0);

    gate.leave();
    Future<Integer> next = executor.submit(() -> source.read(new byte[2], 0, 2));
    Thread.sleep(200);
    gate.endVideo();
    ExecutionException error =
        assertThrows(ExecutionException.class, () -> next.get(1, TimeUnit.SECONDS));
    assertTrue(error.getCause() instanceof IOException);
    assertEquals(Collections.singletonList(0L), upstream.openedAt);
  }

  @Test
  public void theNextVideoReadsAtOnceAfterTheOneBeforeWasLeft() throws Exception {
    HeldLoadGate gate = new HeldLoadGate();
    gate.leave();
    gate.nextVideo();
    RecordingSource upstream = new RecordingSource(new byte[] {1, 2, 3, 4});
    // On the executor: a read taken for the video left would wait for good.
    Future<Integer> reads =
        executor.submit(() -> openAndReadTwo(gate, upstream, 0).read(new byte[2], 0, 2));
    assertEquals(2, (int) reads.get(1, TimeUnit.SECONDS));
    assertEquals(0, upstream.closes);
  }

  @Test
  public void aLeftVideosPlaylistReadIsNotClosed() throws Exception {
    // A gzip body cannot be reopened at a byte position.
    HeldLoadGate gate = new HeldLoadGate();
    RecordingSource upstream = new RecordingSource(new byte[] {1, 2, 3, 4});
    DataSource source = openAndReadTwo(gate, upstream, DataSpec.FLAG_ALLOW_GZIP);
    gate.leave();
    Future<Integer> next = executor.submit(() -> source.read(new byte[2], 0, 2));
    assertEquals(2, (int) next.get(1, TimeUnit.SECONDS));
    assertEquals(0, upstream.closes);
  }

  @Test
  public void aVideoAheadHeldKeepsItsDownloadOpen() throws Exception {
    HeldLoadGate gate = new HeldLoadGate();
    RecordingSource upstream = new RecordingSource(new byte[] {1, 2, 3, 4});
    DataSource source = openAndReadTwo(gate, upstream, 0);
    gate.setHeld(true);
    assertEquals(2, source.read(new byte[2], 0, 2));
    assertEquals(0, upstream.closes);
  }

  @Test
  public void aFocusedPausedPlayerCountsAsPlayingAtOnce() {
    ExoPlayer player = mock(ExoPlayer.class);
    when(player.getPlayWhenReady()).thenReturn(false);
    NetworkPriority.register(player);
    try {
      shadowOf(Looper.getMainLooper()).idle();
      assertFalse(NetworkPriority.isAnyPlaying());

      NetworkPriority.setFocused(player, true);
      assertTrue(NetworkPriority.isAnyPlaying());
      shadowOf(Looper.getMainLooper()).idleFor(NetworkPriority.SAMPLE_INTERVAL_MS, TimeUnit.MILLISECONDS);
      assertTrue(NetworkPriority.isAnyPlaying());

      NetworkPriority.setFocused(player, false);
      shadowOf(Looper.getMainLooper()).idleFor(NetworkPriority.SAMPLE_INTERVAL_MS, TimeUnit.MILLISECONDS);
      assertFalse(NetworkPriority.isAnyPlaying());
    } finally {
      unregister(player);
    }
  }

  @Test
  public void aFocusedPausedPlayerShortOfBufferIsStarved() {
    ExoPlayer player = mock(ExoPlayer.class);
    when(player.getPlayWhenReady()).thenReturn(false);
    when(player.isLoading()).thenReturn(true);
    when(player.getPlaybackState()).thenReturn(Player.STATE_BUFFERING);
    when(player.getTotalBufferedDuration()).thenReturn(0L);
    when(player.getDuration()).thenReturn(10_000L);
    when(player.getCurrentMediaItem()).thenReturn(MediaItem.fromUri(Uri.parse(PLAYING)));
    NetworkPriority.register(player);
    try {
      shadowOf(Looper.getMainLooper()).idle();
      assertFalse(NetworkPriority.isForegroundStarved());

      NetworkPriority.setFocused(player, true);
      shadowOf(Looper.getMainLooper()).idleFor(NetworkPriority.SAMPLE_INTERVAL_MS, TimeUnit.MILLISECONDS);
      assertTrue(NetworkPriority.isForegroundStarved());
      assertTrue(NetworkPriority.shouldHeldVideoWait(LEFT));

      NetworkPriority.setFocused(player, false);
      shadowOf(Looper.getMainLooper()).idleFor(NetworkPriority.SAMPLE_INTERVAL_MS, TimeUnit.MILLISECONDS);
      assertFalse(NetworkPriority.isForegroundStarved());
    } finally {
      unregister(player);
    }
  }

  @Test
  public void aLeftPlayerStillBufferingIsNoNeighbourLoading() {
    // Its download is closed (the gate), so it stays buffering until the user comes back.
    ExoPlayer player = mock(ExoPlayer.class);
    when(player.getPlayWhenReady()).thenReturn(false);
    when(player.isLoading()).thenReturn(true);
    when(player.getPlaybackState()).thenReturn(Player.STATE_BUFFERING);
    when(player.getDuration()).thenReturn(C.TIME_UNSET);
    NetworkPriority.register(player);
    try {
      shadowOf(Looper.getMainLooper()).idle();
      assertTrue(NetworkPriority.shouldPreloadsWait());

      NetworkPriority.setLeft(player, true);
      shadowOf(Looper.getMainLooper())
          .idleFor(NetworkPriority.SAMPLE_INTERVAL_MS, TimeUnit.MILLISECONDS);
      assertFalse(NetworkPriority.shouldPreloadsWait());

      NetworkPriority.setLeft(player, false);
      shadowOf(Looper.getMainLooper())
          .idleFor(NetworkPriority.SAMPLE_INTERVAL_MS, TimeUnit.MILLISECONDS);
      assertTrue(NetworkPriority.shouldPreloadsWait());
    } finally {
      unregister(player);
    }
  }

  @Test
  public void theSampleNotesTheStarvedPlayersVideo() {
    ExoPlayer player = mock(ExoPlayer.class);
    when(player.getPlayWhenReady()).thenReturn(true);
    when(player.isLoading()).thenReturn(true);
    when(player.getPlaybackState()).thenReturn(Player.STATE_BUFFERING);
    when(player.getTotalBufferedDuration()).thenReturn(0L);
    when(player.getDuration()).thenReturn(C.TIME_UNSET);
    when(player.getCurrentMediaItem()).thenReturn(MediaItem.fromUri(Uri.parse(PLAYING)));
    NetworkPriority.register(player);
    try {
      shadowOf(Looper.getMainLooper()).idle();
      assertTrue(NetworkPriority.isForegroundStarved());
      assertFalse(NetworkPriority.shouldHeldVideoWait(PLAYING));
      assertTrue(NetworkPriority.shouldHeldVideoWait(LEFT));
    } finally {
      unregister(player);
    }
  }
}
