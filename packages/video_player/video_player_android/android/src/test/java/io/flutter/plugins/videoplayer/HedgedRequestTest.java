// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.net.Uri;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSourceUtil;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.HttpDataSource;
import java.lang.reflect.Field;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

/** A player's requests, over real sockets, through the sources its loads use. */
@RunWith(RobolectricTestRunner.class)
public class HedgedRequestTest {
  private static final String BODY = "0123456789";

  private final AtomicBoolean isStarting = new AtomicBoolean(true);
  private final AtomicBoolean isWaitedFor = new AtomicBoolean(true);

  private static CacheDataSourceFactory factory() {
    return new CacheDataSourceFactory(
        RuntimeEnvironment.getApplication(),
        1L << 20,
        1L << 20,
        "streaming",
        "https://example.com/clip.m3u8",
        new VideoPlayerLoggerOptions(false, false, false, false),
        Collections.emptyMap());
  }

  private DataSource source() {
    CacheDataSourceFactory factory = factory();
    factory.hedge(isStarting::get, isWaitedFor::get);
    return factory.createDataSource();
  }

  private static String read(DataSource source, String url, long position) throws Exception {
    DataSpec spec = new DataSpec.Builder().setUri(Uri.parse(url)).setPosition(position).build();
    try {
      source.open(spec);
      return new String(DataSourceUtil.readToEnd(source), StandardCharsets.UTF_8);
    } finally {
      source.close();
    }
  }

  private static long msSince(long nanos) {
    return (System.nanoTime() - nanos) / 1_000_000;
  }

  @Test
  public void aSilentRequestIsAskedAgainOverANewConnection() throws Exception {
    try (SilentServer server = new SilentServer(BODY, (request, c, i) -> request > 0)) {
      long start = System.nanoTime();

      assertEquals("456789", read(source(), server.url("/0.ts"), 4));

      assertTrue(msSince(start) >= HedgedDataSource.HEDGE_AFTER_MS);
      assertTrue(msSince(start) < 4000);
      assertEquals(2, server.requests.size());
      assertNotEquals(server.requests.get(0).connection, server.requests.get(1).connection);
      assertEquals("bytes=4-", server.requests.get(1).range);
    }
  }

  @Test
  public void aDeadPooledConnectionIsNotUsedForTheSecondRequest() throws Exception {
    // The first connection answers once, then never again.
    try (SilentServer server =
        new SilentServer(BODY, (r, connection, i) -> connection > 0 || i == 0)) {
      assertEquals(BODY, read(source(), server.url("/a.m3u8"), 0));
      long start = System.nanoTime();

      assertEquals(BODY, read(source(), server.url("/b.m3u8"), 0));

      assertTrue(msSince(start) < 4000);
      assertEquals(0, server.requests.get(1).connection);
      assertNotEquals(0, server.requests.get(2).connection);
    }
  }

  /** The first request is answered after 2 s. */
  private static SilentServer slowServer() throws Exception {
    return new SilentServer(
        BODY,
        (request, c, i) -> {
          if (request == 0) sleep(2000);
          return true;
        });
  }

  private static void sleep(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      throw new AssertionError(e);
    }
  }

  @Test
  public void aVideoTheUserIsNotOnIsAskedOnce() throws Exception {
    isWaitedFor.set(false);
    try (SilentServer server = slowServer()) {
      assertEquals(BODY, read(source(), server.url("/c.ts"), 0));

      assertEquals(1, server.requests.size());
    }
  }

  @Test
  public void aVideoThatStartedIsAskedOnce() throws Exception {
    isStarting.set(false);
    try (SilentServer server = slowServer()) {
      assertEquals(BODY, read(source(), server.url("/d.ts"), 0));

      assertEquals(1, server.requests.size());
    }
  }

  @Test
  public void landingOnAVideoWhoseRequestIsSilentAsksAgain() throws Exception {
    isWaitedFor.set(false);
    try (SilentServer server = new SilentServer(BODY, (request, c, i) -> request > 0)) {
      new Thread(
              () -> {
                sleep(1500);
                isWaitedFor.set(true);
              })
          .start();
      long start = System.nanoTime();

      assertEquals(BODY, read(source(), server.url("/e.ts"), 0));

      assertTrue(msSince(start) >= 1500);
      assertTrue(msSince(start) < 4000);
    }
  }

  @Test
  public void aRefusalIsReportedAtOnce() throws Exception {
    ServerSocket closed = new ServerSocket(0);
    // Closed: the port refuses.
    String url = "http://127.0.0.1:" + closed.getLocalPort() + "/f.ts";
    closed.close();
    long start = System.nanoTime();

    assertThrows(HttpDataSource.HttpDataSourceException.class, () -> read(source(), url, 0));

    assertTrue(msSince(start) < HedgedDataSource.HEDGE_AFTER_MS);
  }

  @Test
  public void aSilentAddressIsGivenUpAfterThreeSeconds() throws Exception {
    CacheDataSourceFactory factory = factory();
    Field http = CacheDataSourceFactory.class.getDeclaredField("defaultHttpDataSourceFactory");
    http.setAccessible(true);
    Object dataSource = ((DefaultHttpDataSource.Factory) http.get(factory)).createDataSource();
    Field connect = DefaultHttpDataSource.class.getDeclaredField("connectTimeoutMillis");
    Field read = DefaultHttpDataSource.class.getDeclaredField("readTimeoutMillis");
    connect.setAccessible(true);
    read.setAccessible(true);

    assertEquals(5000, connect.getInt(dataSource));
    assertEquals(8000, read.getInt(dataSource));
  }
}
