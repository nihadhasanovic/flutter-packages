// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import androidx.media3.common.C;
import androidx.media3.common.util.NetworkTypeObserver;
import androidx.media3.datasource.cache.ContentMetadata;
import androidx.media3.datasource.cache.SimpleCache;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

@RunWith(RobolectricTestRunner.class)
public class LaunchDownloadTest {
  /** More than a download ahead takes on a slow network. */
  private static final int SEGMENT_BYTES = 300 * 1024;

  private static final Map<String, String> FILES =
      Map.of(
          "/v.m3u8",
          "#EXTM3U\n"
              + "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=540x960\nv_540.m3u8\n"
              + "#EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=720x1280\nv_720.m3u8\n",
          "/v_540.m3u8",
          "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2,\nv_540_00001.ts\n#EXT-X-ENDLIST\n",
          "/v_720.m3u8",
          "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2,\nv_720_00001.ts\n#EXT-X-ENDLIST\n",
          "/v_720_00001.ts",
          "s".repeat(SEGMENT_BYTES));

  private final Context context = RuntimeEnvironment.getApplication();
  private final List<String> requests = Collections.synchronizedList(new ArrayList<>());
  private ServerSocket server;
  private String url;

  @Before
  public void setUp() throws IOException {
    NetworkTypeObserver.resetForTests();
    server = new ServerSocket(0, 10, InetAddress.getLoopbackAddress());
    url = "http://127.0.0.1:" + server.getLocalPort() + "/v.m3u8";
    new Thread(this::serve).start();
    Files.write(
        new File(context.getFilesDir(), LaunchPreload.FILE_NAME).toPath(),
        ("{\"url\":\"" + url + "\",\"cacheDirectory\":\"launch_test\",\"maxCacheBytes\":1000000}")
            .getBytes(StandardCharsets.UTF_8));
  }

  @After
  public void tearDown() throws IOException {
    server.close();
  }

  /** As the CDN does for a compressed playlist, without a length. */
  private void serve() {
    while (!server.isClosed()) {
      try (Socket socket = server.accept()) {
        BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
        String path = in.readLine().split(" ")[1];
        while (!in.readLine().isEmpty()) {}
        requests.add(path);
        String file = FILES.get(path);
        OutputStream out = socket.getOutputStream();
        out.write(
            ("HTTP/1.1 " + (file == null ? "404 Not Found" : "200 OK") + "\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        if (file != null) out.write(file.getBytes(StandardCharsets.UTF_8));
      } catch (IOException e) {
        // Closed.
      }
    }
  }

  // The main thread, which the launch keeps busy, has not told the meter the type of network yet.
  @Test
  public void theNetworkNotKnownYet_itDownloadsTheQualityThePlayerPicks() throws Exception {
    LaunchDownload.Video launch = LaunchDownload.start(context).video.get(5, TimeUnit.SECONDS);
    launch.ended.get(5, TimeUnit.SECONDS);

    assertEquals(url, launch.uri);
    assertEquals(List.of("/v.m3u8", "/v_720.m3u8", "/v_720_00001.ts", "/v_540.m3u8"), requests);
  }

  @Test
  public void onASlowNetwork_itTakesTheWholeSegment() throws Exception {
    LaunchDownload.start(context).video.get(5, TimeUnit.SECONDS).ended.get(5, TimeUnit.SECONDS);

    SimpleCache cache =
        SimpleCacheSingleton.getInstance(context, 1000000, "launch_test").simpleCache;
    String segment = url.replace("v.m3u8", "v_720_00001.ts");
    assertEquals(SEGMENT_BYTES, cache.getCachedBytes(segment, 0, C.LENGTH_UNSET));
  }

  @Test
  public void theirLengthIsKnown_onceThePlaylistsAreSaidToBeInTheCache() throws Exception {
    LaunchDownload launch = LaunchDownload.start(context);
    SimpleCache cache =
        SimpleCacheSingleton.getInstance(context, 1000000, "launch_test").simpleCache;
    List<Long> lengths = new ArrayList<>();
    launch
        .video
        .thenCompose(
            video ->
                video.playlistsCached.thenRun(
                    () -> {
                      for (String key : cache.getKeys()) {
                        // Not those of another test's server.
                        if (!key.startsWith(url.replace("v.m3u8", ""))) continue;
                        lengths.add(
                            ContentMetadata.getContentLength(cache.getContentMetadata(key)));
                      }
                    }))
        .get(5, TimeUnit.SECONDS);

    assertTrue(lengths.size() >= 2);
    assertFalse(lengths.contains(-1L));
  }
}
