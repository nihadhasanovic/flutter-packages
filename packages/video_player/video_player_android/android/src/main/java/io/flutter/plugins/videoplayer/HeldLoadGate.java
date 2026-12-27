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
import java.util.function.Predicate;

/**
 * Stops the segment downloads of a pooled player the user is not on. A video left (paused after
 * playing or focused, or parked) closes its download until the user comes back to it ({@link
 * #leave}). What the cache holds of it still loads: put back to its start, it shows that frame as
 * the user returns, not the one it was left at. A video ahead that can start holds its reads while
 * the video the user is on is short of buffer ({@link NetworkPriority#shouldHeldVideoWait}). On a
 * slow network it downloads nothing while a video just opened needs the network for itself ({@link
 * NetworkPriority#shouldAheadVideoWait}).
 *
 * <p>The load control stops a paused player only between segments: a left video's segment still
 * downloading went on to its end beside the first segment of the video landed on. Swiped through
 * 0.6-0.35 s apart at 20 Mbit/s, about two such downloads were running at each landing against at
 * most one of the landed video's own, and over half of the bytes were segments of videos already
 * swiped past. A video ahead loads until it can start, so that it moves on landing, and the rest of
 * its segment waits.
 *
 * <p>A held read does not stop the download: the socket's receive buffer (1 MB to start on
 * Android) took in most of a first segment meanwhile, and the rest arrived within 50 ms of a 1.2 s
 * hold ending. A closed download stops; reopened, it goes on from the byte it stopped at, the
 * bytes before it in the cache.
 */
@UnstableApi
final class HeldLoadGate {
  private volatile boolean isHeld;
  /** Counts the player's videos; a data source belongs to the one it was made for. */
  private volatile int video;
  /** The video the user left, whose download is closed, or -1. */
  private volatile int leftVideo = -1;
  /** Whether the user has not been on the video yet. */
  private volatile boolean isAhead;
  /** One for all gates: a video ahead waits for another player's video ({@link #wakeAll}). */
  private static final Object signal = new Object();

  /** The videos waiting look again whether they may load. Any thread. */
  static void wakeAll() {
    synchronized (signal) {
      signal.notifyAll();
    }
  }

  /** Main thread. The user is on the video: it loads. */
  void land() {
    isAhead = false;
    setHeld(false);
  }

  /** Main thread. A video played, landed on or replaced lets its reads go on at once. */
  void setHeld(boolean held) {
    isHeld = held;
    if (!held) {
      leftVideo = -1;
      wakeAll();
    }
  }

  /**
   * Main thread. The user left the video: its download closes at its next read, and reopens where
   * it stopped once the video is played or focused again ({@link #setHeld}).
   */
  void leave() {
    isHeld = true;
    leftVideo = video;
  }

  /**
   * Main thread, before the player is given its next video: data sources made from here on belong
   * to it. A read of the video before that waits closed ends once woken ({@link #setHeld}), after
   * the player has released the video, which then ignores the error.
   */
  void nextVideo() {
    video++;
    isAhead = true;
  }

  /** Main thread, after the player was stopped or released: a read waiting closed ends. */
  void endVideo() {
    video++;
    wakeAll();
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

  /**
   * {@code factory}'s data sources for the video {@code url}, each read first waiting here. {@code
   * isCached} says whether what a data source is asked to open can be read without the network.
   */
  @NonNull
  DataSource.Factory wrap(
      @NonNull DataSource.Factory factory,
      @NonNull String url,
      @NonNull Predicate<DataSpec> isCached) {
    return () -> new GatedDataSource(factory.createDataSource(), url, isCached, video);
  }

  private final class GatedDataSource implements DataSource, TransferListener {
    private final DataSource upstream;
    private final String url;
    private final Predicate<DataSpec> isCached;
    private final int ownVideo;
    @Nullable private DataSpec dataSpec;
    private long bytesRead;
    private boolean isUpstreamOpen;
    /** Whether the bytes read now come from the network, not from the cache. */
    private boolean isDownloading;

    GatedDataSource(
        @NonNull DataSource upstream,
        @NonNull String url,
        @NonNull Predicate<DataSpec> isCached,
        int ownVideo) {
      this.upstream = upstream;
      this.url = url;
      this.isCached = isCached;
      this.ownVideo = ownVideo;
      upstream.addTransferListener(this);
    }

    @Override
    public void onTransferInitializing(
        @NonNull DataSource source, @NonNull DataSpec dataSpec, boolean isNetwork) {}

    @Override
    public void onTransferStart(
        @NonNull DataSource source, @NonNull DataSpec dataSpec, boolean isNetwork) {
      isDownloading = isNetwork;
    }

    @Override
    public void onBytesTransferred(
        @NonNull DataSource source, @NonNull DataSpec dataSpec, boolean isNetwork, int bytes) {}

    @Override
    public void onTransferEnd(
        @NonNull DataSource source, @NonNull DataSpec dataSpec, boolean isNetwork) {
      isDownloading = false;
    }

    @Override
    public void addTransferListener(@NonNull TransferListener transferListener) {
      upstream.addTransferListener(transferListener);
    }

    @Override
    public long open(@NonNull DataSpec dataSpec) throws IOException {
      this.dataSpec = dataSpec;
      bytesRead = 0;
      // Not opened to be closed at its first read: the network's buffers take in part of it.
      if (isOthersTurn() && !isPlaylist(dataSpec) && !isCached.test(dataSpec)) {
        awaitTurn();
      }
      long length = upstream.open(dataSpec);
      isUpstreamOpen = true;
      return length;
    }

    @Override
    public int read(@NonNull byte[] buffer, int offset, int length) throws IOException {
      DataSpec spec = dataSpec;
      if (isDownloading && isClosed() && spec != null && !isPlaylist(spec)) {
        closeUntilTurn(spec);
      }
      long waited = await(url);
      if (waited > 0 && Vpm.isEnabled()) {
        Vpm.log("heldWait id=" + Uri.parse(url).getLastPathSegment() + " ms=" + waited);
      }
      int read = upstream.read(buffer, offset, length);
      if (read > 0) {
        bytesRead += read;
      }
      return read;
    }

    /** A playlist's body is gzip, and cannot be reopened at a byte position. */
    private boolean isPlaylist(@NonNull DataSpec spec) {
      return spec.isFlagSet(DataSpec.FLAG_ALLOW_GZIP);
    }

    /** Whether the video is ahead of the user, and another one needs the network for itself. */
    private boolean isOthersTurn() {
      return isAhead && NetworkPriority.shouldAheadVideoWait(url);
    }

    /** Whether the video's download stays closed for now. */
    private boolean isClosed() {
      return leftVideo == ownVideo || isOthersTurn();
    }

    /** Closes the download, waits for its turn and reopens it where it stopped. */
    private void closeUntilTurn(@NonNull DataSpec spec) throws IOException {
      if (isUpstreamOpen) {
        isUpstreamOpen = false;
        upstream.close();
        if (Vpm.isEnabled()) {
          Vpm.log(
              (leftVideo == ownVideo ? "leftClose" : "aheadClose") + " id="
                  + Uri.parse(url).getLastPathSegment() + " at=" + bytesRead);
        }
      }
      final long start = System.nanoTime();
      awaitTurn();
      upstream.open(spec.subrange(bytesRead));
      isUpstreamOpen = true;
      if (Vpm.isEnabled()) {
        Vpm.log(
            "leftResume id=" + Uri.parse(url).getLastPathSegment() + " at=" + bytesRead
                + " ms=" + elapsedMsSince(start));
      }
    }

    /**
     * Waits until the user comes back to the video left, or it is the turn of the one ahead. Throws
     * if the player moved on to another video, or stopped, meanwhile. No time limit: each of those
     * wakes it, and a video paused on screen stays closed.
     */
    private void awaitTurn() throws IOException {
      synchronized (signal) {
        while (isClosed() && video == ownVideo) {
          try {
            // A video ahead also looks again by itself: nothing wakes it as the network gets fast.
            signal.wait(leftVideo == ownVideo ? 0 : NetworkPriority.SAMPLE_INTERVAL_MS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
          }
        }
      }
      if (video != ownVideo) {
        throw new IOException("The player moved on from this video");
      }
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
      isUpstreamOpen = false;
      dataSpec = null;
      upstream.close();
    }
  }
}
