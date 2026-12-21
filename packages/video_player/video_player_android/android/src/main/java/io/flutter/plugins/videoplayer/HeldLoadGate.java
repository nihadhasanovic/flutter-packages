// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.net.Uri;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.List;
import java.util.Map;

/**
 * Holds the reads of a pooled player the user is not on while the video they are on is short of
 * buffer ({@link NetworkPriority#shouldHeldVideoWait}): a video left (paused after playing or
 * focused, or parked), or a video ahead that shows its first frame.
 *
 * <p>The load control stops a paused player only between segments: a left video's segment still
 * downloading went on to its end beside the first segment of the video landed on. Swiped through
 * 0.6-0.35 s apart at 20 Mbit/s, about two such downloads were running at each landing against at
 * most one of the landed video's own, and over half of the bytes were segments of videos already
 * swiped past. A video ahead loads until its first frame, which shows on landing in place of the
 * cover, and the rest of its segment waits.
 */
@UnstableApi
final class HeldLoadGate {
  private volatile boolean isHeld;
  private final Object signal = new Object();

  /** Main thread. A video played, landed on or replaced lets its reads go on at once. */
  void setHeld(boolean held) {
    isHeld = held;
    if (!held) {
      synchronized (signal) {
        signal.notifyAll();
      }
    }
  }

  /**
   * Blocks while the video {@code url} is held and should wait, for at most {@link
   * NetworkPriority#MAX_PRELOAD_WAIT_MS}. Returns the time waited. A canceled load is not
   * interrupted (Media3's loader only flags it): it goes on once the player holds another video.
   */
  long await(@NonNull String url) throws InterruptedIOException {
    if (!isHeld || !NetworkPriority.shouldHeldVideoWait(url)) {
      return 0;
    }
    final long start = System.nanoTime();
    synchronized (signal) {
      while (isHeld
          && NetworkPriority.shouldHeldVideoWait(url)
          && elapsedMsSince(start) < NetworkPriority.MAX_PRELOAD_WAIT_MS) {
        try {
          signal.wait(NetworkPriority.SAMPLE_INTERVAL_MS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new InterruptedIOException();
        }
      }
    }
    return elapsedMsSince(start);
  }

  private static long elapsedMsSince(long startNanos) {
    return (System.nanoTime() - startNanos) / 1_000_000L;
  }

  /** {@code factory}'s data sources for the video {@code url}, each read first waiting here. */
  @NonNull
  DataSource.Factory wrap(@NonNull DataSource.Factory factory, @NonNull String url) {
    return () -> new GatedDataSource(factory.createDataSource(), url);
  }

  private final class GatedDataSource implements DataSource {
    private final DataSource upstream;
    private final String url;

    GatedDataSource(@NonNull DataSource upstream, @NonNull String url) {
      this.upstream = upstream;
      this.url = url;
    }

    @Override
    public void addTransferListener(@NonNull TransferListener transferListener) {
      upstream.addTransferListener(transferListener);
    }

    @Override
    public long open(@NonNull DataSpec dataSpec) throws IOException {
      return upstream.open(dataSpec);
    }

    @Override
    public int read(@NonNull byte[] buffer, int offset, int length) throws IOException {
      long waited = await(url);
      if (waited > 0 && Vpm.isEnabled()) {
        Vpm.log("heldWait id=" + Uri.parse(url).getLastPathSegment() + " ms=" + waited);
      }
      return upstream.read(buffer, offset, length);
    }

    @Nullable
    @Override
    public Uri getUri() {
      return upstream.getUri();
    }

    @NonNull
    @Override
    public Map<String, List<String>> getResponseHeaders() {
      return upstream.getResponseHeaders();
    }

    @Override
    public void close() throws IOException {
      upstream.close();
    }
  }
}
