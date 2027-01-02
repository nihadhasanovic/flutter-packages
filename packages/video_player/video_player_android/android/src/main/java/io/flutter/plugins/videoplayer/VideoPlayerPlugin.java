// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.LongSparseArray;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.annotation.VisibleForTesting;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.cache.CacheDataSink;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.exoplayer.offline.Downloader;

import org.jetbrains.annotations.NotNull;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

import io.flutter.FlutterInjector;
import io.flutter.Log;
import io.flutter.embedding.engine.plugins.FlutterPlugin;
import io.flutter.embedding.engine.plugins.activity.ActivityAware;
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding;
import io.flutter.plugin.common.BinaryMessenger;
import io.flutter.plugins.videoplayer.platformview.PlatformVideoViewFactory;
import io.flutter.plugins.videoplayer.platformview.PlatformViewVideoPlayer;
import io.flutter.plugins.videoplayer.texture.TextureVideoPlayer;
import io.flutter.view.TextureRegistry;
import kotlin.Result;
import kotlin.Unit;
import kotlin.jvm.functions.Function1;

/** Android platform implementation of the VideoPlayerPlugin. */
public class VideoPlayerPlugin implements FlutterPlugin, ActivityAware, AndroidVideoPlayerApi {
  private static final String TAG = "VideoPlayerPlugin";

  private final LongSparseArray<VideoPlayer> videoPlayers = new LongSparseArray<>();
  private FlutterState flutterState;
  @Nullable private PlaybackMetrics.Channel metricsChannel;
  @Nullable private FeedPlayerPool feedPlayerPool;
  private final VideoPlayerOptions sharedOptions = new VideoPlayerOptions();
  private long nextPlayerIdentifier = 1;

  @UnstableApi
  private final Map<String, Downloader> preloadDownloadersByUri = new ConcurrentHashMap<>();

  /**
   * How long a canceled preload goes on in case its video's player prepares: Dart cancels a
   * video's preload as it gives the video a player, whose prepare follows in the same frame.
   */
  static final long HAND_OFF_MS = 100;

  /**
   * The size of the cache files a segment prefetch writes. The cache lets a reader read only the
   * files a writer has finished, and blocks it on the rest until that writer stops: a player that
   * prepares while its video's first segment is still being prefetched starts on the files already
   * written instead of waiting for the whole segment (up to ~1.2 MB). 256 KB holds ~0.5 s of the
   * 720p rendition, the buffer a start needs; each file is a row in the cache's database.
   */
  @VisibleForTesting static final long PREFETCH_FRAGMENT_BYTES = 256 * 1024;

  /**
   * The same on a slow network, where 256 KB take up to half a second: a first frame needs 60-120
   * KB of them.
   */
  @VisibleForTesting static final long SLOW_NETWORK_FRAGMENT_BYTES = 64 * 1024;

  /** Canceled preloads within {@link #HAND_OFF_MS}, by URI. Main thread. */
  private final Map<String, Downloader> handOffs = new ConcurrentHashMap<>();

  private final ExecutorService preloadExecutor = Executors.newFixedThreadPool(2);
  // Playlist-only prefetches (segmentCount 0) run apart, so a run of them never queues ahead of
  // the segment prefetches of the videos next in line. Several at once only while no video plays
  // (PlaylistMemory.prefetchInTurn).
  private final ExecutorService playlistExecutor =
      Executors.newFixedThreadPool(PlaylistMemory.SLOTS);
  private final Handler mainThreadHandler = new Handler(Looper.getMainLooper());

  /** How long {@link #dispose(long)} lets a stopped player tear its decoders down before release. */
  private static final long RELEASE_DELAY_MS = 1000;

  /** Players stopped by {@link #dispose(long)} that are not released yet. */
  private final Set<VideoPlayer> playersToRelease = new HashSet<>();

  /** Register this with the v2 embedding for the plugin to respond to lifecycle callbacks. */
  public VideoPlayerPlugin() {}

  @Override
  public void onAttachedToEngine(@NonNull FlutterPluginBinding binding) {
    final FlutterInjector injector = FlutterInjector.instance();
    ApplicationContextHolder.set(binding.getApplicationContext());
    this.flutterState =
        new FlutterState(
            binding.getApplicationContext(),
            binding.getBinaryMessenger(),
            injector.flutterLoader()::getLookupKeyForAsset,
            injector.flutterLoader()::getLookupKeyForAsset,
            binding.getTextureRegistry());
    flutterState.startListening(this, binding.getBinaryMessenger());
    metricsChannel = new PlaybackMetrics.Channel(binding.getBinaryMessenger(), videoPlayers::get);
    // The feeds' players; created on the first feed video (FeedPlayerPool.create).
    feedPlayerPool =
        new FeedPlayerPool(
            binding.getApplicationContext(),
            binding.getBinaryMessenger(),
            binding.getTextureRegistry(),
            this::handOffPreload);

    // Housekeeping for the per-video cached-segment metadata files (runs off the main thread).
    CachedSegmentIndex.scheduleCleanup(binding.getApplicationContext());

    binding
        .getPlatformViewRegistry()
        .registerViewFactory(
            "plugins.flutter.dev/video_player_android",
            new PlatformVideoViewFactory(videoPlayers::get));
  }

  /** The download {@link #warmUp} began, until the activity's engine takes it. Main thread. */
  @Nullable
  @OptIn(markerClass = UnstableApi.class)
  private static LaunchDownload launchDownload;

  /** Whether this engine took the launch's download. */
  private boolean launchDownloadTaken;

  /**
   * Begins the download of the app's saved video ({@link LaunchDownload}). Called first thing in
   * the activity's {@code onCreate}, it has a head start on the engine, which takes ~150 ms of the
   * main thread to attach this plugin. Optional: the download otherwise begins at that attach.
   */
  @OptIn(markerClass = UnstableApi.class)
  public static void warmUp(@NonNull Context context) {
    launchDownload = LaunchDownload.start(context.getApplicationContext());
  }

  /**
   * The app's screen starts: its saved video downloads, before Dart runs. Not on the engine's
   * attach: engines started in the background (a push message, a home screen widget, a scheduled
   * task) attach every plugin too, and must not download a video nobody opened.
   */
  @OptIn(markerClass = UnstableApi.class)
  @Override
  public void onAttachedToActivity(@NonNull ActivityPluginBinding binding) {
    if (launchDownloadTaken) {
      return;
    }
    launchDownloadTaken = true;
    if (launchDownload == null) {
      warmUp(binding.getActivity());
    }
    launchDownload.video.thenAccept(this::takeOver);
    launchDownload = null;
    Activity activity = binding.getActivity();
    if (isOpenedForVideo(activity.getIntent())) {
      Context context = activity.getApplicationContext();
      binding.addOnSaveStateListener(
          new ActivityPluginBinding.OnSaveInstanceStateListener() {
            @Override
            public void onSaveInstanceState(@NonNull Bundle state) {}

            /** Called right after the attach, with null unless Android restores the screen. */
            @Override
            public void onRestoreInstanceState(@Nullable Bundle state) {
              // A restored screen, started from the launcher too, comes with its first, old intent.
              if (state == null) preloadExecutor.execute(() -> LaunchDownload.openCache(context));
            }
          });
    }
  }

  /** A link to a reel, a post or a profile, of the web or of the app's own scheme. */
  private static final Pattern VIDEO_LINK = Pattern.compile("/(reels|post|profile)/");

  /**
   * Whether the app starts to show a reel, a post or a profile: by its link, or by a tapped
   * notification about one. Their video otherwise waits for the cache to open, half a second with a
   * full one. Other starts are left alone: opening it meanwhile delays their first screen.
   */
  @VisibleForTesting
  static boolean isOpenedForVideo(@Nullable Intent intent) {
    // Started from the recent apps, the intent is an old one, which the app does not follow again.
    if (intent == null || (intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) {
      return false;
    }
    String link = intent.getDataString();
    if (link != null) return VIDEO_LINK.matcher(link).find();
    // Firebase puts the message's data into the intent.
    return "SOCIAL".equals(intent.getStringExtra("type"));
  }

  @Override
  public void onDetachedFromActivityForConfigChanges() {}

  @Override
  public void onReattachedToActivityForConfigChanges(@NonNull ActivityPluginBinding binding) {}

  @Override
  public void onDetachedFromActivity() {}

  @Override
  public void onDetachedFromEngine(@NonNull FlutterPluginBinding binding) {
    if (flutterState == null) {
      Log.wtf(TAG, "Detached from the engine before registering to it.");
    }
    flutterState.stopListening(binding.getBinaryMessenger());
    if (metricsChannel != null) {
      metricsChannel.dispose();
      metricsChannel = null;
    }
    // Before the engine goes: a frame reaching the texture of a detached engine crashes it.
    if (feedPlayerPool != null) {
      feedPlayerPool.dispose();
      feedPlayerPool = null;
    }
    flutterState = null;
    onDestroy();
  }

  private void disposeAllPlayers() {
    for (int i = 0; i < videoPlayers.size(); i++) {
      videoPlayers.valueAt(i).dispose();
    }
    videoPlayers.clear();
    // Released now, while their surfaces can still be released with the engine.
    for (VideoPlayer player : playersToRelease) {
      player.dispose();
    }
    playersToRelease.clear();
  }

  @OptIn(markerClass = UnstableApi.class)
  public void onDestroy() {
    // The whole FlutterView is being destroyed. Here we release resources acquired for all
    // instances
    // of VideoPlayer. Once https://github.com/flutter/flutter/issues/19358 is resolved this may
    // be replaced with just asserting that videoPlayers.isEmpty().
    // https://github.com/flutter/flutter/issues/20989 tracks this.
    disposeAllPlayers();
    for (Downloader downloader : preloadDownloadersByUri.values()) {
      downloader.cancel();
    }
    preloadDownloadersByUri.clear();
    for (Downloader downloader : handOffs.values()) {
      downloader.cancel();
    }
    handOffs.clear();
    preloadExecutor.shutdownNow();
    playlistExecutor.shutdownNow();
  }

  @Override
  public void initialize() {
    disposeAllPlayers();
  }

  @OptIn(markerClass = UnstableApi.class)
  @Override
  public long createForPlatformView(@NonNull CreationOptions options) {
    final VideoAsset videoAsset = videoAssetWithOptions(options);

      BufferOptionsMessage bufferOptionsMessage = options.getBufferOptions();
      LoggerOptionsMessage loggerOptionsMessage = options.getLoggerOptions();

      VideoPlayerBufferOptions videoPlayerBufferOptions = new VideoPlayerBufferOptions(
              bufferOptionsMessage != null ? bufferOptionsMessage.getMinBufferMs() : 15000L,
              bufferOptionsMessage != null ? bufferOptionsMessage.getMaxBufferMs() : 30000L,
              bufferOptionsMessage != null ? bufferOptionsMessage.getBufferForPlaybackMs() : 2000L,
              bufferOptionsMessage != null ? bufferOptionsMessage.getBufferForPlaybackAfterRebufferMs() : 2000L,
              bufferOptionsMessage != null ? bufferOptionsMessage.getMinDurationForQualityIncreaseMs() : 3000L,
              bufferOptionsMessage != null ? bufferOptionsMessage.getMaxDurationForQualityDecreaseMs() : 3000L,
              bufferOptionsMessage != null ? bufferOptionsMessage.getMinDurationToRetainAfterDiscardMs() : 3000L,
              Math.toIntExact(bufferOptionsMessage != null ? bufferOptionsMessage.getMaxWidthToDiscard() : 1279),
              Math.toIntExact(bufferOptionsMessage != null ? bufferOptionsMessage.getMaxHeightToDiscard() : 719),
              bufferOptionsMessage != null ? bufferOptionsMessage.getBandwidthFraction() : 0.85f,
              bufferOptionsMessage != null ? bufferOptionsMessage.getBufferedFractionToLiveEdgeForQualityIncrease() : 0.75f,
              bufferOptionsMessage != null ? bufferOptionsMessage.getPlayingMinBufferMs() : null,
              bufferOptionsMessage != null ? bufferOptionsMessage.getPlayingMaxBufferMs() : null
      );

      VideoPlayerLoggerOptions videoPlayerLoggerOptions = new VideoPlayerLoggerOptions(
              loggerOptionsMessage == null || loggerOptionsMessage.getEnableTransferListenerLogs(),
              loggerOptionsMessage == null || loggerOptionsMessage.getEnableBandwidthListenerLogs(),
              loggerOptionsMessage == null || loggerOptionsMessage.getEnableAdaptiveTrackSelectionLogs(),
              loggerOptionsMessage == null || loggerOptionsMessage.getEnableCacheDataSourceLogs()
      );


      long id = nextPlayerIdentifier++;
    final String streamInstance = Long.toString(id);
    VideoPlayerOptions playerOptions = new VideoPlayerOptions(sharedOptions);
    playerOptions.backBufferDurationMs = options.getBackBufferDurationMs();

    VideoPlayer videoPlayer =
        PlatformViewVideoPlayer.create(
            flutterState.applicationContext,
            VideoPlayerEventCallbacks.bindTo(flutterState.binaryMessenger, streamInstance),
            videoAsset,
            playerOptions,
                videoPlayerBufferOptions,
                videoPlayerLoggerOptions
                );

    registerPlayerInstance(videoPlayer, id);
    return id;
  }

  @OptIn(markerClass = UnstableApi.class)
  @Override
  public @NonNull TexturePlayerIds createForTextureView(@NonNull CreationOptions options) {
    final VideoAsset videoAsset = videoAssetWithOptions(options);

      BufferOptionsMessage bufferOptionsMessage = options.getBufferOptions();
      LoggerOptionsMessage loggerOptionsMessage = options.getLoggerOptions();

      VideoPlayerBufferOptions videoPlayerBufferOptions = new VideoPlayerBufferOptions(
              bufferOptionsMessage != null ? bufferOptionsMessage.getMinBufferMs() : 15000L,
              bufferOptionsMessage != null ? bufferOptionsMessage.getMaxBufferMs() : 30000L,
              bufferOptionsMessage != null ? bufferOptionsMessage.getBufferForPlaybackMs() : 2000L,
              bufferOptionsMessage != null ? bufferOptionsMessage.getBufferForPlaybackAfterRebufferMs() : 2000L,
              bufferOptionsMessage != null ? bufferOptionsMessage.getMinDurationForQualityIncreaseMs() : 3000L,
              bufferOptionsMessage != null ? bufferOptionsMessage.getMaxDurationForQualityDecreaseMs() : 3000L,
              bufferOptionsMessage != null ? bufferOptionsMessage.getMinDurationToRetainAfterDiscardMs() : 3000L,
              Math.toIntExact(bufferOptionsMessage != null ? bufferOptionsMessage.getMaxWidthToDiscard() : 1279),
              Math.toIntExact(bufferOptionsMessage != null ? bufferOptionsMessage.getMaxHeightToDiscard() : 719),
              bufferOptionsMessage != null ? bufferOptionsMessage.getBandwidthFraction() : 0.85f,
              bufferOptionsMessage != null ? bufferOptionsMessage.getBufferedFractionToLiveEdgeForQualityIncrease() : 0.75f,
              bufferOptionsMessage != null ? bufferOptionsMessage.getPlayingMinBufferMs() : null,
              bufferOptionsMessage != null ? bufferOptionsMessage.getPlayingMaxBufferMs() : null
      );

      VideoPlayerLoggerOptions videoPlayerLoggerOptions = new VideoPlayerLoggerOptions(
              loggerOptionsMessage == null || loggerOptionsMessage.getEnableTransferListenerLogs(),
              loggerOptionsMessage == null || loggerOptionsMessage.getEnableBandwidthListenerLogs(),
              loggerOptionsMessage == null || loggerOptionsMessage.getEnableAdaptiveTrackSelectionLogs(),
              loggerOptionsMessage == null || loggerOptionsMessage.getEnableCacheDataSourceLogs()
      );

    long id = nextPlayerIdentifier++;
    final String streamInstance = Long.toString(id);
    TextureRegistry.SurfaceProducer handle = VideoSurfaceProducers.create(flutterState.textureRegistry);
    VideoPlayerOptions playerOptions = new VideoPlayerOptions(sharedOptions);
    playerOptions.backBufferDurationMs = options.getBackBufferDurationMs();

    VideoPlayer videoPlayer =
        TextureVideoPlayer.create(
            flutterState.applicationContext,
            VideoPlayerEventCallbacks.bindTo(flutterState.binaryMessenger, streamInstance),
            handle,
            videoAsset,
            playerOptions,
                videoPlayerBufferOptions,
                videoPlayerLoggerOptions
                );

    registerPlayerInstance(videoPlayer, id);
    return new TexturePlayerIds(id, handle.id());
  }

  private @NonNull VideoAsset videoAssetWithOptions(@NonNull CreationOptions options) {
    final @NonNull String uri = options.getUri();
    if (uri.startsWith("asset:")) {
      return VideoAsset.fromAssetUrl(uri);
    } else if (uri.startsWith("rtsp:")) {
      return VideoAsset.fromRtspUrl(uri);
    } else {
      VideoAsset.StreamingFormat streamingFormat = VideoAsset.StreamingFormat.UNKNOWN;
      PlatformVideoFormat formatHint = options.getFormatHint();
      if (formatHint != null) {
        switch (formatHint) {
          case SS:
            streamingFormat = VideoAsset.StreamingFormat.SMOOTH;
            break;
          case DASH:
            streamingFormat = VideoAsset.StreamingFormat.DYNAMIC_ADAPTIVE;
            break;
          case HLS:
            streamingFormat = VideoAsset.StreamingFormat.HTTP_LIVE;
            break;
        }
      }
      return VideoAsset.fromRemoteUrl(
          uri, streamingFormat, options.getHttpHeaders(), options.getUserAgent());
    }
  }

  private void registerPlayerInstance(VideoPlayer player, long id) {
    // Set up the instance-specific API handler, and make sure it is removed when the player is
    // disposed.
    BinaryMessenger messenger = flutterState.binaryMessenger;
    final String channelSuffix = Long.toString(id);
    VideoPlayerInstanceApi.Companion.setUp(messenger, player, channelSuffix);
    player.setDisposeHandler(
        () -> VideoPlayerInstanceApi.Companion.setUp(messenger, null, channelSuffix));

    videoPlayers.put(id, player);
  }

  @NonNull
  private VideoPlayer getPlayer(long playerId) {
    VideoPlayer player = videoPlayers.get(playerId);

    // Avoid a very ugly un-debuggable NPE that results in returning a null player.
    if (player == null) {
      String message = "No player found with playerId <" + playerId + ">";
      if (videoPlayers.size() == 0) {
        message += " and no active players created by the plugin.";
      }
      throw new IllegalStateException(message);
    }

    return player;
  }

  @Override
  public void dispose(long playerId) {
    VideoPlayer player = getPlayer(playerId);
    videoPlayers.remove(playerId);
    // Released right away, the player kept the main thread waiting until its playback thread had
    // torn the decoders down: 45 ms on average, up to 76 ms, for each video passed while flinging
    // the feed. Stopped first, it has little left to wait for when it is released.
    player.stopForDispose();
    playersToRelease.add(player);
    mainThreadHandler.postDelayed(
        () -> {
          if (playersToRelease.remove(player)) {
            player.dispose();
          }
        },
        RELEASE_DELAY_MS);
  }

  @Override
  public void setMixWithOthers(boolean mixWithOthers) {
    sharedOptions.mixWithOthers = mixWithOthers;
  }

    @Override
    public void setCacheOptions(@NotNull CacheOptionsMessage msg) {
        sharedOptions.cacheDirectory = msg.getCacheDirectory();
        sharedOptions.maxCacheBytes = msg.getMaxCacheBytes();
        sharedOptions.maxFileBytes = msg.getMaxFileBytes();
        sharedOptions.enableCache = msg.getEnableCache();
    }

  // Data-only cache warming (Tier A): downloads exactly the first `segmentCount` HLS segments
  // into the same SimpleCache singleton and with the same upstream/cache-key configuration as
  // playback (see CacheDataSourceFactory), via ExactHlsSegmentDownloader - no renderers, no
  // decoder, no VideoPlayer/ExoPlayer instance is created. Runs on a background executor;
  // preloadDownloadersByUri lets cancelPreload() interrupt an in-flight download for a URI.
  @OptIn(markerClass = UnstableApi.class)
  @Override
  public void preloadIntoCache(
      @NonNull String uri,
      long segmentCount,
      @NonNull Map<String, String> httpHeaders,
      @NonNull Function1<? super Result<Unit>, Unit> callback) {
    if (!sharedOptions.enableCache) {
      ResultCompat.success(null, callback);
      return;
    }
    cancelPreload(uri);
    // Not kept for a player: the new download writes the same cache.
    Downloader previous = handOffs.remove(uri);
    if (previous != null) {
      previous.cancel();
    }

    DefaultHttpDataSource.Factory httpDataSourceFactory = new DefaultHttpDataSource.Factory();
    httpDataSourceFactory.setUserAgent("ExoPlayer");
    httpDataSourceFactory.setAllowCrossProtocolRedirects(true);
    httpDataSourceFactory.setDefaultRequestProperties(httpHeaders);
    // Preload downloads count toward the shared bandwidth estimate, so the variant ABR and the
    // next preload pick follows the network sooner (on a slow network most downloads are
    // preloads, and without them the estimate stays at its optimistic initial value longer).
    httpDataSourceFactory.setTransferListener(
        SharedBandwidthMeter.get(flutterState.applicationContext));

    if (segmentCount == 0) {
      if (feedPlayerPool != null) feedPlayerPool.warmUpNextPlayer();
      // Playlists only, into memory (PlaylistMemory), on their own thread: a run of them never
      // queues ahead of the segment prefetches of the videos next in line.
      DataSource.Factory network = CountingDataSource.wrap(httpDataSourceFactory);
      playlistExecutor.execute(
          () -> {
            Throwable error = null;
            try {
              PlaylistMemory.prefetchInTurn(
                  network,
                  Uri.parse(uri),
                  ExactHlsSegmentDownloader.bitrateEstimate(flutterState.applicationContext),
                  NetworkPriority::isAnyPlaying);
            } catch (Exception e) {
              error = e;
            }
            final Throwable finalError = error;
            mainThreadHandler.post(
                () -> {
                  if (finalError != null) {
                    ResultCompat.failure(finalError, callback);
                  } else {
                    ResultCompat.success(null, callback);
                  }
                });
          });
      return;
    }

    SimpleCache simpleCache =
        SimpleCacheSingleton.getInstance(
                flutterState.applicationContext,
                sharedOptions.maxCacheBytes,
                sharedOptions.cacheDirectory)
            .simpleCache;

    CacheDataSource.Factory cacheDataSourceFactory =
        prefetchCacheDataSourceFactory(
            simpleCache, CountingDataSource.wrap(httpDataSourceFactory));

    Downloader downloader =
        new ExactHlsSegmentDownloader(
            flutterState.applicationContext, cacheDataSourceFactory, uri, (int) segmentCount);

    preloadDownloadersByUri.put(uri, downloader);

    preloadExecutor.execute(
        () -> {
          Throwable error = null;
          try {
            // Data Saver asks apps to use as little data as they can: only the players around the
            // video on screen load, not the videos further out. Playlists (segmentCount 0) are a
            // few KB each. Checked here: its two system calls took up to 10 ms on the main thread.
            if (!isDataSaverOn(flutterState.applicationContext)) {
              downloader.download(null);
            }
          } catch (InterruptedException e) {
            // Canceled via cancelPreload() - not an error condition.
            Thread.currentThread().interrupt();
          } catch (Exception e) {
            // CacheWriter surfaces cancellation as InterruptedIOException (an IOException),
            // not InterruptedException, so a canceled preload lands here rather than above.
            if (!((ExactHlsSegmentDownloader) downloader).isCanceled()) {
              error = e;
              Log.e(TAG, "preloadIntoCache failed for uri=" + uri, e);
            }
          } finally {
            preloadDownloadersByUri.remove(uri, downloader);
          }
          final Throwable finalError = error;
          mainThreadHandler.post(
              () -> {
                if (finalError != null) {
                  ResultCompat.failure(finalError, callback);
                } else {
                  ResultCompat.success(null, callback);
                }
              });
        });
  }

  /**
   * Takes over the launch's download, one segment as {@link #preloadIntoCache} would. Registered as
   * Dart's preloads are, so Dart can cancel it, a later preload of the same video replaces it, and
   * the video's player goes on with it ({@link #handOffPreload}): the first pooled player loads the
   * video beside it, before Dart asks for it ({@link FeedPlayerPool#loadAtLaunch}). It does so once
   * the playlists are in the cache: a player that waited for the download to write one did not know
   * where it ends and asked the network for it again (~95 ms at a cold launch).
   */
  @VisibleForTesting
  @OptIn(markerClass = UnstableApi.class)
  void takeOver(@NonNull LaunchDownload.Video launch) {
    if (preloadDownloadersByUri.putIfAbsent(launch.uri, launch.downloader) != null) {
      // Dart asked for this video already: its own preload goes on.
      launch.downloader.cancel();
      return;
    }
    launch.ended.thenRun(() -> preloadDownloadersByUri.remove(launch.uri, launch.downloader));
    Map<String, Object> poolSetup = launch.poolSetup;
    if (poolSetup == null) return;
    launch.playlistsCached.thenRun(
        () ->
            // At once if they are there as the plugin attaches, as they are when the video was
            // loaded before: a post waits ~200 ms behind the start of the app's Dart code.
            Util.postOrRun(
                mainThreadHandler,
                () -> {
                  if (feedPlayerPool != null) feedPlayerPool.loadAtLaunch(launch.uri, poolSetup);
                }));
  }

  /** Whether Android's Data Saver applies to this app now: it is on, and the network is metered. */
  static boolean isDataSaverOn(@NonNull Context context) {
    ConnectivityManager connectivity = context.getSystemService(ConnectivityManager.class);
    return connectivity != null
        && connectivity.isActiveNetworkMetered()
        && connectivity.getRestrictBackgroundStatus()
            == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED;
  }

  @OptIn(markerClass = UnstableApi.class)
  @Override
  public void cancelPreload(@NonNull String uri) {
    Downloader downloader = preloadDownloadersByUri.remove(uri);
    if (downloader == null) {
      return;
    }
    // Kept going for HAND_OFF_MS: if the video's player prepares meanwhile it takes the download
    // over (handOffPreload), else it stops.
    handOffs.put(uri, downloader);
    mainThreadHandler.postDelayed(
        () -> {
          if (handOffs.remove(uri, downloader)) {
            downloader.cancel();
          }
        },
        HAND_OFF_MS);
  }

  /**
   * The cache source a segment prefetch writes through, in {@link #PREFETCH_FRAGMENT_BYTES} files,
   * or {@link #SLOW_NETWORK_FRAGMENT_BYTES} ones.
   * No explicit CacheKeyFactory - defaults to URI-based keys, same as
   * CacheDataSourceFactory.createDataSource() (which also passes a null factory), so preload and
   * playback resolve to identical cache keys. As for a player, playlists fetched ahead ({@link
   * PlaylistMemory}) come from memory instead of the network, and a segment the CDN was asked for
   * ahead is asked for in the parts it then has ({@link FirstMebibyteDataSource}).
   */
  @VisibleForTesting
  @OptIn(markerClass = UnstableApi.class)
  static CacheDataSource.Factory prefetchCacheDataSourceFactory(
      @NonNull SimpleCache cache, @NonNull DataSource.Factory network) {
    return new CacheDataSource.Factory()
        .setCache(cache)
        .setUpstreamDataSourceFactory(
            () ->
                new PlaylistMemory.ServingDataSource(
                    new FirstMebibyteDataSource(network.createDataSource())))
        .setCacheWriteDataSinkFactory(
            () ->
                new CacheDataSink(
                    cache,
                    NetworkPriority.isFastNetwork()
                        ? PREFETCH_FRAGMENT_BYTES
                        : SLOW_NETWORK_FRAGMENT_BYTES));
  }

  /**
   * A pooled player prepares {@code uri}: a preload of it that is running goes on for that player,
   * just canceled by Dart or not (the launch's own, which Dart does not know: it otherwise waited
   * for the player, which waited for the part of the cache it was writing). Returns what stops it
   * once the player leaves the video, or null.
   *
   * <p>One that has not asked for a segment is dropped, as the player loads the video now. Handed
   * over while it waited for a thread, it started 7-28 s later in fast swiping at 20 Mbit/s, for a
   * video long left, and kept both threads from the videos ahead. Handed over while it waited for
   * the players, it began the segment as the player asked for it, which then waited for a whole
   * {@link #PREFETCH_FRAGMENT_BYTES} file where its first frame takes 60-120 KB.
   */
  @VisibleForTesting
  @Nullable
  @OptIn(markerClass = UnstableApi.class)
  Runnable handOffPreload(@NonNull String uri) {
    Downloader downloader = handOffs.remove(uri);
    if (downloader == null) {
      downloader = preloadDownloadersByUri.remove(uri);
    }
    if (downloader == null) {
      return null;
    }
    if (!(downloader instanceof ExactHlsSegmentDownloader)
        || !((ExactHlsSegmentDownloader) downloader).hasBegunSegment()) {
      downloader.cancel();
      return null;
    }
    ((ExactHlsSegmentDownloader) downloader).handOff();
    return downloader::cancel;
  }

  @Override
  public @NonNull String getLookupKeyForAsset(@NonNull String asset, @Nullable String packageName) {
    return packageName == null
        ? flutterState.keyForAsset.get(asset)
        : flutterState.keyForAssetAndPackageName.get(asset, packageName);
  }

  private interface KeyForAssetFn {
    String get(String asset);
  }

  private interface KeyForAssetAndPackageName {
    String get(String asset, String packageName);
  }

  private static final class FlutterState {
    final Context applicationContext;
    final BinaryMessenger binaryMessenger;
    final KeyForAssetFn keyForAsset;
    final KeyForAssetAndPackageName keyForAssetAndPackageName;
    final TextureRegistry textureRegistry;

    FlutterState(
        Context applicationContext,
        BinaryMessenger messenger,
        KeyForAssetFn keyForAsset,
        KeyForAssetAndPackageName keyForAssetAndPackageName,
        TextureRegistry textureRegistry) {
      this.applicationContext = applicationContext;
      this.binaryMessenger = messenger;
      this.keyForAsset = keyForAsset;
      this.keyForAssetAndPackageName = keyForAssetAndPackageName;
      this.textureRegistry = textureRegistry;
    }

    void startListening(VideoPlayerPlugin methodCallHandler, BinaryMessenger messenger) {
      AndroidVideoPlayerApi.Companion.setUp(messenger, methodCallHandler);
    }

    void stopListening(BinaryMessenger messenger) {
      AndroidVideoPlayerApi.Companion.setUp(messenger, null);
    }
  }
}