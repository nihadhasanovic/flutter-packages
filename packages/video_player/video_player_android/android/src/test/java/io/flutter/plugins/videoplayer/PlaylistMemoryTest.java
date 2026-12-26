// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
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
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public final class PlaylistMemoryTest {
  private static final Uri MASTER = Uri.parse("https://cdn.example/abc.m3u8");
  private static final Uri V720 = Uri.parse("https://cdn.example/abc_720.m3u8");
  private static final Uri V360 = Uri.parse("https://cdn.example/abc_360.m3u8");

  /** Serves fixed bodies by URI and records what was opened. */
  private static final class FakeNetwork implements DataSource {
    final Map<Uri, byte[]> bodies = new HashMap<>();
    final List<DataSpec> opened = new ArrayList<>();
    private byte[] body;
    private int position;

    @Override
    public void addTransferListener(@NonNull TransferListener transferListener) {}

    @Override
    public long open(@NonNull DataSpec dataSpec) throws IOException {
      opened.add(dataSpec);
      body = bodies.get(dataSpec.uri);
      if (body == null) throw new IOException("no body for " + dataSpec.uri);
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
  }

  @Test
  public void prefetchKeepsTheMultivariantAndEveryMediaPlaylistFlaggedForTheMeter()
      throws IOException {
    FakeNetwork network = new FakeNetwork();
    network.bodies.put(
        MASTER,
        bytes(
            "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=720x1280,CODECS=\"avc1.64001f,mp4a.40.2\"\n"
                + "abc_720.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=360x640,CODECS=\"avc1.64001f,mp4a.40.2\"\n"
                + "abc_360.m3u8\n"));
    network.bodies.put(V720, bytes("#EXTM3U\n#EXT-X-TARGETDURATION:2\n"));
    network.bodies.put(V360, bytes("#EXTM3U\n#EXT-X-TARGETDURATION:3\n"));

    PlaylistMemory.prefetch(() -> network, MASTER);

    assertArrayEquals(network.bodies.get(MASTER), PlaylistMemory.get(MASTER));
    assertArrayEquals(network.bodies.get(V720), PlaylistMemory.get(V720));
    assertArrayEquals(network.bodies.get(V360), PlaylistMemory.get(V360));
    assertEquals(3, network.opened.size());
    for (DataSpec spec : network.opened) {
      assertTrue(spec.isFlagSet(DataSpec.FLAG_MIGHT_NOT_USE_FULL_NETWORK_SPEED));
    }
  }

  @Test
  public void anAnswerThatIsNoPlaylistIsNotKept() {
    FakeNetwork network = new FakeNetwork();
    network.bodies.put(MASTER, bytes("<html>Sign in to the Wi-Fi</html>"));

    assertThrows(IOException.class, () -> PlaylistMemory.prefetch(() -> network, MASTER));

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
    assertEquals(2, mostPrefetchesOpenAtOnce(false));
    assertEquals(1, mostPrefetchesOpenAtOnce(true));
  }

  /**
   * Starts two prefetches of a media playlist each, on two threads, through a network that holds
   * each request open 200 ms, and returns how many requests were open at once.
   */
  private static int mostPrefetchesOpenAtOnce(boolean videoPlaying) throws Exception {
    AtomicInteger open = new AtomicInteger();
    AtomicInteger most = new AtomicInteger();
    DataSource.Factory network = () -> new SlowNetwork(open, most);
    ExecutorService threads = Executors.newFixedThreadPool(2);
    try {
      List<Future<?>> done = new ArrayList<>();
      for (String name : new String[] {"a", "b"}) {
        Uri uri = Uri.parse("https://cdn.example/" + name + ".m3u8");
        done.add(
            threads.submit(
                () -> {
                  PlaylistMemory.prefetchInTurn(network, uri, videoPlaying);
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
