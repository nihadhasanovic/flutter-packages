// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter;
import io.flutter.Log;
import java.io.File;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Downloads the video the app saved for its first screen ({@link LaunchPreload}), its playlists and
 * first segment, into the players' cache, on a thread of its own. It needs no engine, so it can
 * begin with the app's activity, while the engine still starts ({@link VideoPlayerPlugin#warmUp});
 * the plugin takes it over once it is attached to that activity.
 */
@UnstableApi
final class LaunchDownload {
  private static final String TAG = "LaunchDownload";

  /** The saved video and its download, as that begins. Never completes when there is none. */
  static final class Video {
    @NonNull final String uri;
    @NonNull final ExactHlsSegmentDownloader downloader;

    /** What the last launch made its players with ({@link FeedPlayerPool#readSetup}), or null. */
    @Nullable final Map<String, Object> poolSetup;

    /** Once the playlists its player reads first are in the cache. */
    final CompletableFuture<Void> playlistsCached = new CompletableFuture<>();

    /** Once the download is over, whole or not. */
    final CompletableFuture<Void> ended = new CompletableFuture<>();

    Video(
        @NonNull String uri,
        @NonNull ExactHlsSegmentDownloader downloader,
        @Nullable Map<String, Object> poolSetup) {
      this.uri = uri;
      this.downloader = downloader;
      this.poolSetup = poolSetup;
    }
  }

  final CompletableFuture<Video> video = new CompletableFuture<>();

  private LaunchDownload() {}

  @NonNull
  static LaunchDownload start(@NonNull Context context) {
    LaunchDownload launch = new LaunchDownload();
    new Thread(() -> launch.run(context), TAG).start();
    return launch;
  }

  private void run(@NonNull Context context) {
    Video started = null;
    try {
      // It learns the type of network once the main thread is free, for the players' first pick.
      DefaultBandwidthMeter meter = SharedBandwidthMeter.get(context);
      LaunchPreload saved =
          LaunchPreload.read(
              new File(context.getFilesDir(), LaunchPreload.FILE_NAME), System.currentTimeMillis());
      if (saved == null || VideoPlayerPlugin.isDataSaverOn(context)) return;
      DefaultHttpDataSource.Factory network =
          new DefaultHttpDataSource.Factory()
              .setUserAgent("ExoPlayer")
              .setAllowCrossProtocolRedirects(true)
              .setTransferListener(meter);
      SimpleCache cache =
          SimpleCacheSingleton.getInstance(context, saved.maxCacheBytes, saved.cacheDirectory)
              .simpleCache;
      ExactHlsSegmentDownloader downloader =
          new ExactHlsSegmentDownloader(
              context,
              VideoPlayerPlugin.prefetchCacheDataSourceFactory(
                  cache, CountingDataSource.wrap(network)),
              saved.uri,
              1);
      // The first video on screen, and nothing else loads yet: its whole segment, on any network.
      downloader.handOff();
      started = new Video(saved.uri, downloader, FeedPlayerPool.readSetup(context));
      CompletableFuture<Void> playlistsCached = started.playlistsCached;
      downloader.setOnPlaylistsCached(() -> playlistsCached.complete(null));
      video.complete(started);
      downloader.download(null);
    } catch (Exception e) {
      // Best effort: the player downloads what is missing. A cancel lands here too.
      if (started == null || !started.downloader.isCanceled()) {
        Log.e(TAG, "launch video not downloaded", e);
      }
    } finally {
      if (started != null) started.ended.complete(null);
    }
  }

  /** Opens the players' cache with the settings the last launch made its players with. */
  static void openCache(@NonNull Context context) {
    Map<String, Object> setup = FeedPlayerPool.readSetup(context);
    if (setup == null || !Boolean.TRUE.equals(setup.get("enableCache"))) return;
    try {
      long maxCacheBytes = ((Number) setup.get("maxCacheBytes")).longValue();
      SimpleCacheSingleton.getInstance(
          context, maxCacheBytes, (String) setup.get("cacheDirectory"));
    } catch (RuntimeException e) {
      // Another app version may have saved the setup. The first video opens the cache.
      Log.e(TAG, "cache not opened", e);
    }
  }
}
