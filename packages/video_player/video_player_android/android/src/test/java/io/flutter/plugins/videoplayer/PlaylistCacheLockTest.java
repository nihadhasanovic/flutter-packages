// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import android.net.Uri;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSourceUtil;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.cache.CacheSpan;
import androidx.media3.datasource.cache.SimpleCache;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

/** A player and a file that another load, a preload or an abandoned player, holds in the cache. */
@RunWith(RobolectricTestRunner.class)
public class PlaylistCacheLockTest {
  private static final String BODY = "#EXTM3U";

  /** Opens {@code path} with a player's source while the cache's lock on it is taken. */
  private static void whileHeld(String path, Check check) throws Exception {
    SimpleCache cache =
        SimpleCacheSingleton.getInstance(
                RuntimeEnvironment.getApplication(), 1L << 20, "streaming")
            .simpleCache;
    DataSource source =
        new CacheDataSourceFactory(
                RuntimeEnvironment.getApplication(),
                1L << 20,
                1L << 20,
                "streaming",
                "https://example.com/clip.m3u8",
                new VideoPlayerLoggerOptions(false, false, false, false),
                Collections.emptyMap())
            .createDataSource();
    ExecutorService loader = Executors.newSingleThreadExecutor();
    try (SilentServer server = new SilentServer(BODY, (r, c, i) -> true)) {
      String url = server.url(path);
      CacheSpan lock = cache.startReadWrite(url, 0, -1);
      Future<String> read =
          loader.submit(
              () -> {
                try {
                  source.open(new DataSpec(Uri.parse(url)));
                  return new String(DataSourceUtil.readToEnd(source), StandardCharsets.UTF_8);
                } finally {
                  source.close();
                }
              });
      try {
        check.run(read);
      } finally {
        cache.releaseHoleSpan(lock);
        read.get(5, TimeUnit.SECONDS);
      }
    } finally {
      loader.shutdown();
    }
  }

  private interface Check {
    void run(Future<String> read) throws Exception;
  }

  @Test
  public void aPlaylistIsReadWithoutWaiting() throws Exception {
    whileHeld("/held.m3u8", read -> assertEquals(BODY, read.get(3, TimeUnit.SECONDS)));
  }

  @Test
  public void aSegmentStillWaits() throws Exception {
    whileHeld(
        "/held.ts",
        read -> assertThrows(TimeoutException.class, () -> read.get(1, TimeUnit.SECONDS)));
  }
}
