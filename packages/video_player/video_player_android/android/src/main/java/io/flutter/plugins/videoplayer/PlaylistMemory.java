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
import androidx.media3.datasource.ByteArrayDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSourceUtil;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;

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

  /**
   * Prefetches run at once while no video plays: a profile grid at rest asks for a dozen videos'
   * playlists, and on a CDN miss each request waits ~200 ms for a few hundred bytes.
   */
  static final int SLOTS = 4;

  private static final Semaphore slots = new Semaphore(SLOTS, true);

  private PlaylistMemory() {}

  /**
   * {@link #prefetch}, up to {@link #SLOTS} at once while {@code videoPlaying} is false, and one at
   * a time while it is true, so a playing video never shares the network with more of them. Blocks:
   * call off the main thread.
   */
  static void prefetchInTurn(
      @NonNull DataSource.Factory network, @NonNull Uri uri, boolean videoPlaying)
      throws IOException, InterruptedException {
    int taken = videoPlaying ? SLOTS : 1;
    slots.acquire(taken);
    try {
      prefetch(network, uri);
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

  @VisibleForTesting
  static synchronized void clear() {
    playlists.clear();
  }

  /**
   * Fetches the playlist at {@code uri} and, when it is a multivariant one, every media playlist
   * it lists. The requests are flagged so the bandwidth meter skips them: a body of a few hundred
   * bytes is a noisy sample that could move the variant ABR picks. Blocks: call off the main
   * thread.
   */
  static void prefetch(@NonNull DataSource.Factory network, @NonNull Uri uri) throws IOException {
    DataSource source = network.createDataSource();
    byte[] playlist = fetch(source, uri);
    HlsPlaylist parsed = new HlsPlaylistParser().parse(uri, new ByteArrayInputStream(playlist));
    put(uri, playlist);
    if (parsed instanceof HlsMultivariantPlaylist) {
      List<Uri> mediaPlaylists = ((HlsMultivariantPlaylist) parsed).mediaPlaylistUrls;
      for (Uri mediaPlaylist : mediaPlaylists) {
        if (get(mediaPlaylist) == null) {
          put(mediaPlaylist, fetch(source, mediaPlaylist));
        }
      }
    }
  }

  private static byte[] fetch(DataSource source, Uri uri) throws IOException {
    try {
      source.open(
          new DataSpec.Builder()
              .setUri(uri)
              .setFlags(DataSpec.FLAG_ALLOW_GZIP | DataSpec.FLAG_MIGHT_NOT_USE_FULL_NETWORK_SPEED)
              .build());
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
