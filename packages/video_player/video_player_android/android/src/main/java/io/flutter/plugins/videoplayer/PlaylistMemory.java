// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.net.Uri;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.UriUtil;
import androidx.media3.datasource.ByteArrayDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSourceUtil;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * HLS playlists fetched ahead for videos further away than the segment prefetch reaches, so a
 * fling that lands there does not wait for its playlists. They are kept in memory: written into
 * the disk cache, their many small commits held the cache's lock while players read segments, and
 * those reads got slower.
 */
@UnstableApi
final class PlaylistMemory {
  /** About 60 videos' playlists; each is a few hundred bytes. */
  @VisibleForTesting static final int MAX_PLAYLISTS = 256;

  private static final Map<Uri, byte[]> playlists =
      new LinkedHashMap<Uri, byte[]>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Uri, byte[]> eldest) {
          return size() > MAX_PLAYLISTS;
        }
      };

  /** The files the CDN was made to load ({@link #loadIntoCdn}), the last few hundred. */
  private static final Map<Uri, Boolean> filesInCdn =
      new LinkedHashMap<Uri, Boolean>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Uri, Boolean> eldest) {
          return size() > MAX_PLAYLISTS;
        }
      };

  /**
   * Prefetches run at once on a fast network while no video plays: as many as a profile's grid
   * shows clips. A clip's playlists and its segment's byte take ~1 s on CDN misses, and with four
   * at once two in eight clips tapped 2 s after the grid came to rest had had their turn (S26).
   */
  static final int SLOTS = 16;

  /** The same on a slow network, where they would hold up the covers of the grid's clips. */
  private static final int SLOW_NETWORK_SLOTS = 4;

  /** The CDN's edge answers for a file it has within this, nine times in ten. */
  @VisibleForTesting static final int EDGE_ANSWERS_MS = 150;

  /** Starts the requests for the files beside a main playlist... */
  private static final ScheduledExecutorService timer =
      Executors.newSingleThreadScheduledExecutor();

  /** ...each on a thread of its own. */
  private static final ExecutorService besideThreads = Executors.newCachedThreadPool();

  /** The clip's name in {@link #lastPlace}. */
  private static final String NAME = "{name}";

  /**
   * Where the last clip had the playlist of the quality played first and that one's first segment,
   * from its own folder on. Most clips of a grid have theirs there too.
   */
  @Nullable private static volatile List<String> lastPlace;

  private static final Semaphore slots = new Semaphore(SLOTS, true);

  /** Held by the next prefetch in line: the others see what plays when their turn comes. */
  private static final ReentrantLock nextInLine = new ReentrantLock(true);

  private PlaylistMemory() {}

  /**
   * {@link #prefetch}, several at once while no video plays, and one at a time while {@code
   * videoPlaying} says that one does, so a playing video never shares the network with more of
   * them. Blocks: call off the main thread.
   */
  static void prefetchInTurn(
      @NonNull DataSource.Factory network,
      @NonNull Uri uri,
      long bitrateEstimate,
      @NonNull BooleanSupplier videoPlaying)
      throws IOException, InterruptedException {
    int taken;
    nextInLine.lockInterruptibly();
    try {
      if (videoPlaying.getAsBoolean()) {
        taken = SLOTS;
      } else if (!SharedBandwidthMeter.takesManySmallFiles(bitrateEstimate)) {
        taken = SLOTS / SLOW_NETWORK_SLOTS;
      } else {
        taken = 1;
      }
      slots.acquire(taken);
    } finally {
      nextInLine.unlock();
    }
    try {
      prefetch(network, uri, bitrateEstimate);
    } finally {
      slots.release(taken);
    }
  }

  @VisibleForTesting
  static synchronized void put(@NonNull Uri uri, @NonNull byte[] playlist) {
    playlists.put(uri, playlist);
  }

  @Nullable
  @VisibleForTesting
  static synchronized byte[] get(@NonNull Uri uri) {
    return playlists.get(uri);
  }

  /** Whether the CDN was made to load the start of the file at {@code uri}. Any thread. */
  static synchronized boolean isInCdn(@NonNull Uri uri) {
    return filesInCdn.containsKey(uri);
  }

  @VisibleForTesting
  static synchronized void setInCdn(@NonNull Uri uri) {
    filesInCdn.put(uri, true);
  }

  @VisibleForTesting
  static synchronized void clearAllButPlace() {
    playlists.clear();
    filesInCdn.clear();
  }

  @VisibleForTesting
  static synchronized void clear() {
    clearAllButPlace();
    lastPlace = null;
  }

  /**
   * Fetches the playlist at {@code uri} and, when it is a multivariant one, every media playlist
   * it lists: first the one played at {@code bitrateEstimate}, whose first segment the CDN is made
   * to load. The requests are flagged so the bandwidth meter skips them: a body of a few hundred
   * bytes is a noisy sample that could move the variant ABR picks. Blocks: call off the main
   * thread.
   *
   * <p>On a fast network the files played first are asked for beside a main playlist that has not
   * come after {@link #EDGE_ANSWERS_MS}. The CDN's edge has not got it then, nor the clip's other
   * files (343 of 368 clips), each named only by the one before it and 140-430 ms away: the
   * segment's byte came 619 ms after the clip's turn (p50), against 116 for the clips it has. Not
   * at once: each request may open a connection, and those clips came later for it.
   */
  static void prefetch(
      @NonNull DataSource.Factory network, @NonNull Uri uri, long bitrateEstimate)
      throws IOException {
    DataSource source = network.createDataSource();
    ScheduledFuture<?> filesBeside = null;
    if (SharedBandwidthMeter.takesManySmallFiles(bitrateEstimate)) {
      filesBeside =
          timer.schedule(
              () -> askForFilesBeside(network, uri),
              EDGE_ANSWERS_MS,
              TimeUnit.MILLISECONDS);
    }
    HlsPlaylist playlist;
    try {
      playlist = fetchPlaylist(source, uri);
    } finally {
      if (filesBeside != null) filesBeside.cancel(false);
    }
    if (playlist instanceof HlsMediaPlaylist) {
      loadIntoCdn(source, (HlsMediaPlaylist) playlist);
    } else if (playlist instanceof HlsMultivariantPlaylist) {
      List<Uri> mediaPlaylists =
          PlayedVariantFirst.reorder(
                  (HlsMultivariantPlaylist) playlist, bitrateEstimate, /* cachedSegments= */ null)
              .mediaPlaylistUrls;
      for (Uri mediaPlaylist : mediaPlaylists) {
        byte[] kept = get(mediaPlaylist);
        boolean isPlayedFirst = mediaPlaylist.equals(mediaPlaylists.get(0));
        if (kept != null && !isPlayedFirst) {
          continue;
        }
        HlsPlaylist media =
            kept == null
                ? fetchPlaylist(source, mediaPlaylist)
                : new HlsPlaylistParser().parse(mediaPlaylist, new ByteArrayInputStream(kept));
        if (isPlayedFirst) {
          rememberPlace(uri, mediaPlaylist, (HlsMediaPlaylist) media);
          loadIntoCdn(source, (HlsMediaPlaylist) media);
        }
      }
    }
  }

  /**
   * Asks for the playlist and the first segment that the clip with the main playlist {@code uri}
   * plays first, where the last clip had them, all at once. A playlist found there is kept; a wrong
   * guess is refused. Does not block.
   */
  private static void askForFilesBeside(@NonNull DataSource.Factory network, @NonNull Uri uri) {
    List<String> place = lastPlace;
    String name = nameOf(uri);
    if (place == null || name == null) {
      return;
    }
    Uri playlist = UriUtil.resolveToUri(uri.toString(), place.get(0).replace(NAME, name));
    Uri segment = UriUtil.resolveToUri(uri.toString(), place.get(1).replace(NAME, name));
    if (get(playlist) == null) {
      besideThreads.execute(
          () -> tryQuietly(() -> fetchPlaylist(network.createDataSource(), playlist)));
    }
    if (!isInCdn(segment)) {
      besideThreads.execute(
          () -> tryQuietly(() -> loadIntoCdn(network.createDataSource(), segment, 0)));
    }
  }

  private interface Request {
    void send() throws IOException;
  }

  private static void tryQuietly(Request request) {
    try {
      request.send();
    } catch (IOException | RuntimeException e) {
      // Not there, or no network: the clip's own playlists name its files. Thrown on this
      // thread, anything else would end the app for a request that is only a head start.
    }
  }

  private static void rememberPlace(Uri uri, Uri playlist, HlsMediaPlaylist media) {
    String name = nameOf(uri);
    String folder = uri.toString().substring(0, uri.toString().lastIndexOf('/') + 1);
    if (name == null || media.segments.isEmpty() || !playlist.toString().startsWith(folder)) {
      return;
    }
    String segment = UriUtil.resolve(media.baseUri, media.segments.get(0).url);
    if (segment.startsWith(folder)) {
      lastPlace =
          Arrays.asList(
              playlist.toString().substring(folder.length()).replace(name, NAME),
              segment.substring(folder.length()).replace(name, NAME));
    }
  }

  /** The clip's name: its main playlist's, without the ending. */
  @Nullable
  private static String nameOf(Uri uri) {
    String file = uri.getLastPathSegment();
    return file != null && file.endsWith(".m3u8") ? file.substring(0, file.length() - 5) : null;
  }

  /**
   * Asks for the first byte of {@code playlist}'s first segment, and for the first one of its
   * second mebibyte: a CDN that has not got the file loads the mebibyte around a byte for that, and
   * the player that comes for it later waits less ({@link FirstMebibyteDataSource}). Deep in
   * profiles' grids the CDN had one clip in three; the first 160 KB of the others took 372 ms
   * (p50), and 39 ms for six in seven of them with a byte asked for 3 s before (200 clips, Galaxy
   * S26). The second mebibyte of 34 clips it had not got took 420 ms, and 43 ms for the player that
   * came later (Xiaomi 13 Lite).
   */
  private static void loadIntoCdn(DataSource source, HlsMediaPlaylist playlist)
      throws IOException {
    if (playlist.segments.isEmpty()) {
      return;
    }
    HlsMediaPlaylist.Segment first = playlist.segments.get(0);
    Uri uri = UriUtil.resolveToUri(playlist.baseUri, first.url);
    if (!isInCdn(uri)) {
      loadIntoCdn(source, uri, first.byteRangeOffset);
    }
  }

  private static void loadIntoCdn(DataSource source, Uri uri, long offset) throws IOException {
    fetch(source, oneByte(uri, offset));
    setInCdn(uri);
    try {
      fetch(source, oneByte(uri, offset + FirstMebibyteDataSource.MEBIBYTE));
    } catch (IOException e) {
      // A smaller file, most often.
    }
  }

  private static DataSpec oneByte(Uri uri, long position) {
    return new DataSpec.Builder()
        .setUri(uri)
        .setPosition(position)
        .setLength(1)
        .setFlags(DataSpec.FLAG_MIGHT_NOT_USE_FULL_NETWORK_SPEED)
        .build();
  }

  /** Fetches the playlist at {@code uri} and keeps it, unless the answer is no playlist. */
  private static HlsPlaylist fetchPlaylist(DataSource source, Uri uri) throws IOException {
    byte[] playlist =
        fetch(
            source,
            new DataSpec.Builder()
                .setUri(uri)
                .setFlags(DataSpec.FLAG_ALLOW_GZIP | DataSpec.FLAG_MIGHT_NOT_USE_FULL_NETWORK_SPEED)
                .build());
    HlsPlaylist parsed = new HlsPlaylistParser().parse(uri, new ByteArrayInputStream(playlist));
    put(uri, playlist);
    return parsed;
  }

  private static byte[] fetch(DataSource source, DataSpec dataSpec) throws IOException {
    try {
      source.open(dataSpec);
      return DataSourceUtil.readToEnd(source);
    } finally {
      DataSourceUtil.closeQuietly(source);
    }
  }

  /**
   * Serves whole-file reads of a playlist held here from memory and everything else from {@code
   * delegate}, the player's cache.
   */
  static final class ServingDataSource implements DataSource {
    private final DataSource delegate;
    @Nullable private DataSource current;

    ServingDataSource(@NonNull DataSource delegate) {
      this.delegate = delegate;
    }

    @Override
    public void addTransferListener(@NonNull TransferListener transferListener) {
      delegate.addTransferListener(transferListener);
    }

    @Override
    public long open(@NonNull DataSpec dataSpec) throws IOException {
      byte[] playlist =
          dataSpec.position == 0 && dataSpec.length == C.LENGTH_UNSET ? get(dataSpec.uri) : null;
      current = playlist != null ? new ByteArrayDataSource(playlist) : delegate;
      return current.open(dataSpec);
    }

    @Override
    public int read(@NonNull byte[] buffer, int offset, int length) throws IOException {
      return current.read(buffer, offset, length);
    }

    @Nullable
    @Override
    public Uri getUri() {
      return current == null ? null : current.getUri();
    }

    @NonNull
    @Override
    public Map<String, List<String>> getResponseHeaders() {
      return current == null ? delegate.getResponseHeaders() : current.getResponseHeaders();
    }

    @Override
    public void close() throws IOException {
      DataSource closing = current;
      current = null;
      if (closing != null) {
        closing.close();
      }
    }
  }
}
