// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.net.Uri;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSourceUtil;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public final class PlaylistMemoryTest {
  private static final Uri MASTER = Uri.parse("https://cdn.example/abc.m3u8");
  private static final Uri V720 = Uri.parse("https://cdn.example/abc_720.m3u8");
  private static final Uri V360 = Uri.parse("https://cdn.example/abc_360.m3u8");
  private static final Uri S720 = Uri.parse("https://cdn.example/abc_720_1.ts");
  private static final Uri S360 = Uri.parse("https://cdn.example/abc_360_1.ts");

  /** Bandwidth estimates that the 720 variant fits, and that it doesn't. */
  private static final long FAST = 10_000_000;

  private static final long SLOW = 1_000_000;

  private static final long FAST_NETWORK = NetworkPriority.FAST_NETWORK_BPS;

  /** Serves fixed bodies by URI and records what was opened. */
  private static class FakeNetwork implements DataSource {
    final Map<Uri, byte[]> bodies = new HashMap<>();
    final List<DataSpec> opened = new ArrayList<>();
    private byte[] body;
    private int position;

    List<Uri> openedUris() {
      List<Uri> uris = new ArrayList<>();
      for (DataSpec spec : opened) {
        uris.add(spec.uri);
      }
      return uris;
    }

    @Override
    public void addTransferListener(@NonNull TransferListener transferListener) {}

    @Override
    public long open(@NonNull DataSpec dataSpec) throws IOException {
      opened.add(dataSpec);
      body = bodies.get(dataSpec.uri);
      if (body == null) throw new IOException("no body for " + dataSpec.uri);
      if (dataSpec.position > body.length) throw new IOException("nothing there");
      position = (int) dataSpec.position;
      return body.length - position;
    }

    @Override
    public int read(@NonNull byte[] buffer, int offset, int length) {
      if (position == body.length) return -1;
      int count = Math.min(length, body.length - position);
      System.arraycopy(body, position, buffer, offset, count);
      position += count;
      return count;
    }

    @Nullable
    @Override
    public Uri getUri() {
      return null;
    }

    @NonNull
    @Override
    public Map<String, List<String>> getResponseHeaders() {
      return Collections.emptyMap();
    }

    @Override
    public void close() {}
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  @After
  public void clear() {
    PlaylistMemory.clear();
    SharedBandwidthMeter.isMeasured = false;
  }

  @Test
  public void prefetchKeepsTheMultivariantAndEveryMediaPlaylistFlaggedForTheMeter()
      throws IOException {
    FakeNetwork network = networkWithTwoVariants();

    PlaylistMemory.prefetch(() -> network, MASTER, FAST);

    assertArrayEquals(network.bodies.get(MASTER), PlaylistMemory.get(MASTER));
    assertArrayEquals(network.bodies.get(V720), PlaylistMemory.get(V720));
    assertArrayEquals(network.bodies.get(V360), PlaylistMemory.get(V360));
    assertEquals(5, network.opened.size());
    for (DataSpec spec : network.opened) {
      assertTrue(spec.isFlagSet(DataSpec.FLAG_MIGHT_NOT_USE_FULL_NETWORK_SPEED));
    }
  }

  @Test
  public void prefetchAsksForAByteOfTheFirstSegmentsTwoMebibytesOfTheVariantPlayed()
      throws IOException {
    FakeNetwork fast = networkWithTwoVariants();
    PlaylistMemory.prefetch(() -> fast, MASTER, FAST);
    assertEquals(Arrays.asList(MASTER, V720, S720, S720, V360), fast.openedUris());
    assertEquals(0, fast.opened.get(2).position);
    assertEquals(1, fast.opened.get(2).length);
    // No body there: the other playlists are fetched all the same.
    assertEquals(1 << 20, fast.opened.get(3).position);
    assertEquals(1, fast.opened.get(3).length);
    assertTrue(PlaylistMemory.isInCdn(S720));
    assertFalse(PlaylistMemory.isInCdn(S360));

    PlaylistMemory.clear();
    FakeNetwork slow = networkWithTwoVariants();
    PlaylistMemory.prefetch(() -> slow, MASTER, SLOW);
    assertEquals(Arrays.asList(MASTER, V360, S360, S360, V720), slow.openedUris());
  }

  // The CDN's edge has not got the clip's other files then either.
  @Test
  public void aLateMainPlaylistHasTheClipsOtherFilesAskedForWhereTheLastClipHadThem()
      throws Exception {
    FakeNetwork last = networkWithTwoVariants();
    PlaylistMemory.prefetch(() -> last, MASTER, FAST);

    FakeNetwork next = networkWithTwoVariants();
    Uri main = Uri.parse("https://cdn.example/next/def.m3u8");
    Uri playlist = Uri.parse("https://cdn.example/next/def_720.m3u8");
    Uri segment = Uri.parse("https://cdn.example/next/def_720_1.ts");
    next.bodies.put(playlist, next.bodies.get(V720));
    next.bodies.put(segment, bytes("segment"));
    // The main playlist's answer comes only once the others were asked for.
    CountDownLatch others = new CountDownLatch(2);
    FakeNetwork slow =
        new FakeNetwork() {
          @Override
          public long open(@NonNull DataSpec dataSpec) throws IOException {
            try {
              assertTrue(others.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
              throw new AssertionError(e);
            }
            throw new IOException("offline");
          }
        };
    AtomicInteger sources = new AtomicInteger();
    DataSource.Factory network =
        () ->
            sources.getAndIncrement() == 0
                ? slow
                : new FakeNetwork() {
                  @Override
                  public long open(@NonNull DataSpec dataSpec) throws IOException {
                    bodies.putAll(next.bodies);
                    if (dataSpec.position == 0) others.countDown();
                    return super.open(dataSpec);
                  }
                };

    assertThrows(
        IOException.class, () -> PlaylistMemory.prefetch(network, main, FAST_NETWORK));
    for (int i = 0; i < 100; i++) {
      if (PlaylistMemory.get(playlist) != null && PlaylistMemory.isInCdn(segment)) break;
      Thread.sleep(20);
    }

    assertTrue(PlaylistMemory.get(playlist) != null);
    assertTrue(PlaylistMemory.isInCdn(segment));
  }

  @Test
  public void aMainPlaylistThatComesInTimeHasNothingAskedForBesideIt() throws Exception {
    FakeNetwork last = networkWithTwoVariants();
    PlaylistMemory.prefetch(() -> last, MASTER, FAST);
    PlaylistMemory.clearAllButPlace();

    FakeNetwork network = networkWithTwoVariants();
    PlaylistMemory.prefetch(() -> network, MASTER, FAST_NETWORK);
    Thread.sleep(PlaylistMemory.EDGE_ANSWERS_MS + 50);

    assertEquals(Arrays.asList(MASTER, V720, S720, S720, V360), network.openedUris());
  }

  @Test
  public void aPlaylistKeptBeforeItsMainOneStillHasTheCdnLoadItsSegment() throws IOException {
    FakeNetwork network = networkWithTwoVariants();
    PlaylistMemory.put(V720, network.bodies.get(V720));

    PlaylistMemory.prefetch(() -> network, MASTER, FAST);

    assertEquals(Arrays.asList(MASTER, S720, S720, V360), network.openedUris());
    assertTrue(PlaylistMemory.isInCdn(S720));
  }

  private static FakeNetwork networkWithTwoVariants() {
    FakeNetwork network = new FakeNetwork();
    network.bodies.put(
        MASTER,
        bytes(
            "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=720x1280,CODECS=\"avc1.64001f,mp4a.40.2\"\n"
                + "abc_720.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=360x640,CODECS=\"avc1.64001f,mp4a.40.2\"\n"
                + "abc_360.m3u8\n"));
    for (String variant : new String[] {"720", "360"}) {
      network.bodies.put(
          Uri.parse("https://cdn.example/abc_" + variant + ".m3u8"),
          bytes(
              "#EXTM3U\n#EXT-X-TARGETDURATION:2\n"
                  + ("#EXTINF:2,\nabc_" + variant + "_1.ts\n")
                  + ("#EXTINF:2,\nabc_" + variant + "_2.ts\n")));
      network.bodies.put(
          Uri.parse("https://cdn.example/abc_" + variant + "_1.ts"), bytes("segment"));
    }
    return network;
  }

  @Test
  public void anAnswerThatIsNoPlaylistIsNotKept() {
    FakeNetwork network = new FakeNetwork();
    network.bodies.put(MASTER, bytes("<html>Sign in to the Wi-Fi</html>"));

    assertThrows(IOException.class, () -> PlaylistMemory.prefetch(() -> network, MASTER, FAST));

    assertNull(PlaylistMemory.get(MASTER));
  }

  @Test
  public void servesWholePlaylistsFromMemoryAndEverythingElseFromTheCache() throws IOException {
    FakeNetwork cache = new FakeNetwork();
    cache.bodies.put(V360, bytes("from cache"));
    PlaylistMemory.put(V720, bytes("from memory"));
    PlaylistMemory.ServingDataSource source = new PlaylistMemory.ServingDataSource(cache);

    source.open(new DataSpec(V720));
    assertArrayEquals(bytes("from memory"), DataSourceUtil.readToEnd(source));
    source.close();
    assertTrue(cache.opened.isEmpty());

    source.open(new DataSpec(V360));
    assertArrayEquals(bytes("from cache"), DataSourceUtil.readToEnd(source));
    source.close();

    // A part of a file, as a seek inside it, is the cache's.
    cache.bodies.put(V720, bytes("cached 720"));
    source.open(new DataSpec(V720, 3, -1));
    source.close();
    assertEquals(2, cache.opened.size());
  }

  @Test
  public void prefetchesRunTogetherWhileNoVideoPlaysAndOneAtATimeWhileOneDoes() throws Exception {
    SharedBandwidthMeter.isMeasured = true;
    assertEquals(16, mostPrefetchesOpenAtOnce(20, FAST_NETWORK, () -> false));
    assertEquals(4, mostPrefetchesOpenAtOnce(20, FAST_NETWORK - 1, () -> false));
    assertEquals(1, mostPrefetchesOpenAtOnce(3, FAST_NETWORK, () -> true));
  }

  // No video was loaded yet after the launch: the speed is the one of the last time.
  @Test
  public void prefetchesRunTogetherOnWifiNotSlowLastTimeUntilItIsMeasured() throws Exception {
    long quarterOfLastSpeed = 10_000_000;
    long media3Start = 3_200_000;

    assertEquals(16, mostPrefetchesOpenAtOnce(20, quarterOfLastSpeed, () -> false));
    assertEquals(4, mostPrefetchesOpenAtOnce(20, media3Start, () -> false));
  }

  @Test
  public void prefetchesInLineRunTogetherOnceTheVideoStops() throws Exception {
    long start = System.nanoTime();
    // It stops while the first one loads and the second is next in line.
    BooleanSupplier videoPlaying = () -> System.nanoTime() - start < 100_000_000L;
    assertEquals(3, mostPrefetchesOpenAtOnce(5, FAST_NETWORK, videoPlaying));
  }

  /**
   * Starts {@code count} prefetches of a media playlist each, all at once, through a network that
   * holds each request open 200 ms, and returns how many requests were open at once.
   */
  private static int mostPrefetchesOpenAtOnce(
      int count, long bitrateEstimate, BooleanSupplier videoPlaying) throws Exception {
    AtomicInteger open = new AtomicInteger();
    AtomicInteger most = new AtomicInteger();
    DataSource.Factory network = () -> new SlowNetwork(open, most);
    ExecutorService threads = Executors.newFixedThreadPool(count);
    try {
      List<Future<?>> done = new ArrayList<>();
      for (int i = 0; i < count; i++) {
        Uri uri = Uri.parse("https://cdn.example/" + i + ".m3u8");
        done.add(
            threads.submit(
                () -> {
                  PlaylistMemory.prefetchInTurn(network, uri, bitrateEstimate, videoPlaying);
                  return null;
                }));
      }
      for (Future<?> each : done) {
        each.get();
      }
    } finally {
      threads.shutdownNow();
    }
    return most.get();
  }

  /** Serves a media playlist for any URI, each request held open 200 ms. */
  private static final class SlowNetwork implements DataSource {
    private final AtomicInteger open;
    private final AtomicInteger most;
    private final byte[] body = bytes("#EXTM3U\n#EXT-X-TARGETDURATION:2\n");
    private int position;
    private boolean isOpen;

    SlowNetwork(AtomicInteger open, AtomicInteger most) {
      this.open = open;
      this.most = most;
    }

    @Override
    public void addTransferListener(@NonNull TransferListener transferListener) {}

    @Override
    public long open(@NonNull DataSpec dataSpec) throws IOException {
      isOpen = true;
      most.accumulateAndGet(open.incrementAndGet(), Math::max);
      try {
        Thread.sleep(200);
      } catch (InterruptedException e) {
        throw new IOException(e);
      }
      position = 0;
      return body.length;
    }

    @Override
    public int read(@NonNull byte[] buffer, int offset, int length) {
      if (position == body.length) return -1;
      int count = Math.min(length, body.length - position);
      System.arraycopy(body, position, buffer, offset, count);
      position += count;
      return count;
    }

    @Nullable
    @Override
    public Uri getUri() {
      return null;
    }

    @NonNull
    @Override
    public Map<String, List<String>> getResponseHeaders() {
      return Collections.emptyMap();
    }

    @Override
    public void close() {
      if (isOpen) {
        isOpen = false;
        open.decrementAndGet();
      }
    }
  }

  @Test
  public void keepsOnlyTheMostRecentPlaylists() {
    for (int i = 0; i <= PlaylistMemory.MAX_PLAYLISTS; i++) {
      PlaylistMemory.put(Uri.parse("https://cdn.example/" + i + ".m3u8"), new byte[1]);
    }

    assertNull(PlaylistMemory.get(Uri.parse("https://cdn.example/0.m3u8")));
    assertEquals(
        1,
        PlaylistMemory.get(
                Uri.parse("https://cdn.example/" + PlaylistMemory.MAX_PLAYLISTS + ".m3u8"))
            .length);
  }
}
