// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.net.Uri;
import androidx.media3.datasource.BaseDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSourceUtil;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.OkHttpClient;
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

  /** A request whose {@code opening} says when it is answered, or fails. */
  private static final class FakeRequest extends BaseDataSource {
    interface Opening {
      void run() throws IOException;
    }

    private final Opening opening;
    volatile boolean isClosed;

    FakeRequest(Opening opening) {
      super(/* isNetwork= */ true);
      this.opening = opening;
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
      opening.run();
      return BODY.length();
    }

    @Override
    public int read(byte[] buffer, int offset, int length) {
      return -1;
    }

    @Override
    public Uri getUri() {
      return null;
    }

    @Override
    public void close() {
      isClosed = true;
    }
  }

  /** How long the second request's client waits for a connection. */
  private static int secondConnectTimeoutMs() throws Exception {
    Method create = CacheDataSourceFactory.class.getDeclaredMethod("newConnectionDataSource");
    create.setAccessible(true);
    Field wrapped = CustomHttpDataSource.class.getDeclaredField("wrapped");
    wrapped.setAccessible(true);
    Field client = OkHttpDataSource.class.getDeclaredField("callFactory");
    client.setAccessible(true);
    return ((OkHttpClient) client.get(wrapped.get(create.invoke(factory()))))
        .connectTimeoutMillis();
  }

  /**
   * When a video is answered whose network is gone for {@code goneMs} from its first request on.
   * That one went out on an open connection: TCP repeats it late, as measured on a phone. The
   * second connects as on Android, which asks for a connection at once, after 1 s and after 3 s.
   */
  private long msUntilAnswered(long goneMs) throws Exception {
    final int limitMs = secondConnectTimeoutMs();
    final long start = System.nanoTime();
    DataSource source =
        new HedgedDataSource(
            () -> new FakeRequest(() -> sleep(7700)),
            () ->
                new FakeRequest(
                    () -> {
                      final long asked = msSince(start);
                      for (int afterMs : new int[] {0, 1000, 3000}) {
                        if (afterMs >= limitMs) break;
                        sleep(Math.max(0, asked + afterMs - msSince(start)));
                        if (msSince(start) >= goneMs) return;
                      }
                      sleep(Math.max(0, asked + limitMs - msSince(start)));
                      throw new SocketTimeoutException();
                    }),
            isStarting::get,
            isWaitedFor::get);
    source.open(new DataSpec(Uri.parse("https://example.com/0.ts")));
    return msSince(start);
  }

  private void assertAnsweredWithinASecondOf(long goneMs) throws Exception {
    final long waitedMs = msUntilAnswered(goneMs) - goneMs;
    assertTrue("answered " + waitedMs + " ms after the network was back", waitedMs < 1300);
  }

  @Test
  public void aNetworkBackBeforeTheSecondRequestIsUsed() throws Exception {
    assertAnsweredWithinASecondOf(500);
  }

  @Test
  public void aNetworkBackWhileTheSecondRequestConnectsIsUsed() throws Exception {
    assertAnsweredWithinASecondOf(1500);
  }

  @Test
  public void aNetworkBackAfterTheSecondRequestWasLostIsUsed() throws Exception {
    assertAnsweredWithinASecondOf(4200);
  }

  @Test
  public void aSlowAnswerIsWaitedForAndNotAskedAThirdTime() throws Exception {
    for (long answerMs : new long[] {1500, 3500}) {
      try (SilentServer server =
          new SilentServer(
              BODY,
              (request, c, i) -> {
                sleep(answerMs);
                return true;
              })) {
        long start = System.nanoTime();

        assertEquals(BODY, read(source(), server.url("/slow" + answerMs + ".ts"), 0));

        assertTrue(msSince(start) < answerMs + HedgedDataSource.HEDGE_AFTER_MS);
        assertEquals(2, server.requests.size());
      }
    }
  }

  @Test
  public void aFailingSecondRequestIsSentOnceASecondWhileTheUserWaits() throws Exception {
    final List<DataSource> sent = new CopyOnWriteArrayList<>();
    DataSource source =
        new HedgedDataSource(
            () -> new FakeRequest(() -> sleep(4500)),
            () -> {
              DataSource request =
                  new FakeRequest(
                      () -> {
                        throw new IOException();
                      });
              sent.add(request);
              if (sent.size() == 2) isWaitedFor.set(false);
              return request;
            },
            isStarting::get,
            isWaitedFor::get);
    long start = System.nanoTime();

    source.open(new DataSpec(Uri.parse("https://example.com/0.ts")));

    // Sent after 1 s and 2 s, then the user left.
    assertEquals(2, sent.size());
    assertTrue(msSince(start) >= 4500);
  }

  @Test
  public void aPlayerGivenAnotherVideoLeavesNothingOfItsOpenRequests() throws Exception {
    final CountDownLatch answer = new CountDownLatch(1);
    final List<FakeRequest> sent = new CopyOnWriteArrayList<>();
    DataSource.Factory requests =
        () -> {
          FakeRequest request =
              new FakeRequest(
                  () -> {
                    try {
                      answer.await();
                    } catch (InterruptedException e) {
                      throw new InterruptedIOException();
                    }
                  });
          sent.add(request);
          return request;
        };
    DataSource source =
        new HedgedDataSource(requests, requests, isStarting::get, isWaitedFor::get);
    AtomicBoolean isInterrupted = new AtomicBoolean();
    Thread loader =
        new Thread(
            () -> {
              try {
                source.open(new DataSpec(Uri.parse("https://example.com/0.ts")));
              } catch (IOException e) {
                isInterrupted.set(e instanceof InterruptedIOException);
              }
            });
    loader.start();
    for (int i = 0; i < 150 && sent.size() < 2; i++) sleep(20);

    // As Media3 cancels a load.
    loader.interrupt();
    loader.join(1000);

    assertTrue(isInterrupted.get());
    answer.countDown();
    for (int i = 0; i < 50 && !(sent.get(0).isClosed && sent.get(1).isClosed); i++) sleep(20);
    assertTrue(sent.get(0).isClosed);
    assertTrue(sent.get(1).isClosed);
    assertEquals(2, sent.size());
  }

  @Test
  public void aLeftVideosLateAnswersDoNotReachTheCache() throws Exception {
    final CountDownLatch answer = new CountDownLatch(1);
    try (SilentServer server =
        new SilentServer(
            BODY,
            (request, c, i) -> {
              if (request < 2) {
                try {
                  answer.await();
                } catch (InterruptedException e) {
                  return false;
                }
              }
              return true;
            })) {
      String left = server.url("/left.ts");
      String next = server.url("/next.ts");
      Thread loader =
          new Thread(() -> assertThrows(IOException.class, () -> read(source(), left, 0)));
      loader.start();
      for (int i = 0; i < 150 && server.requests.size() < 2; i++) sleep(20);
      loader.interrupt();
      loader.join(1000);

      assertEquals(BODY, read(source(), next, 0));
      answer.countDown();
      sleep(500);

      SimpleCache cache =
          SimpleCacheSingleton.getInstance(
                  RuntimeEnvironment.getApplication(), 1L << 20, "streaming")
              .simpleCache;
      assertEquals(0, cache.getCachedBytes(left, 0, BODY.length()));
      assertEquals(BODY.length(), cache.getCachedBytes(next, 0, BODY.length()));
      assertEquals(BODY, read(source(), next, 0));
      assertEquals(3, server.requests.size());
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
