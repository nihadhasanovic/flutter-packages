// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.content.Context;
import android.net.ConnectivityManager;
import android.os.Looper;
import android.util.LongSparseArray;
import io.flutter.embedding.engine.plugins.FlutterPlugin;
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding;
import io.flutter.plugin.platform.PlatformViewRegistry;
import io.flutter.plugins.videoplayer.platformview.PlatformVideoViewFactory;
import io.flutter.plugins.videoplayer.platformview.PlatformViewVideoPlayer;
import io.flutter.plugins.videoplayer.texture.TextureVideoPlayer;
import io.flutter.view.TextureRegistry;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.exoplayer.offline.Downloader;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import kotlin.Result;
import kotlin.Unit;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mock;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.mockito.MockitoAnnotations;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

@RunWith(RobolectricTestRunner.class)
public class VideoPlayerPluginTest {
  @Mock private TextureRegistry mockTextureRegistry;
  @Mock private TextureRegistry.SurfaceProducer mockSurfaceProducer;
  @Mock private PlatformViewRegistry mockPlatformViewRegistry;
  private VideoPlayerPlugin plugin;

  @Before
  public void setUp() {
    MockitoAnnotations.openMocks(this);
    when(mockTextureRegistry.createSurfaceProducer()).thenReturn(mockSurfaceProducer);

    FlutterPlugin.FlutterPluginBinding binding = mock(FlutterPlugin.FlutterPluginBinding.class);
    when(binding.getApplicationContext()).thenReturn(mock(Context.class));
    when(binding.getTextureRegistry()).thenReturn(mockTextureRegistry);
    when(binding.getBinaryMessenger())
        .thenReturn(mock(io.flutter.plugin.common.BinaryMessenger.class));
    when(binding.getPlatformViewRegistry()).thenReturn(mockPlatformViewRegistry);

    plugin = new VideoPlayerPlugin();
    plugin.onAttachedToEngine(binding);
  }

  @SuppressWarnings("unchecked")
  private LongSparseArray<VideoPlayer> getVideoPlayers() throws Exception {
    final Field field = VideoPlayerPlugin.class.getDeclaredField("videoPlayers");
    field.setAccessible(true);
    return (LongSparseArray<VideoPlayer>) field.get(plugin);
  }

  // This is only a placeholder test and doesn't actually initialize the plugin.
  @Test
  public void initPluginDoesNotThrow() {
    final VideoPlayerPlugin plugin = new VideoPlayerPlugin();
  }

  @Test
  public void registersPlatformVideoViewFactory() {
    verify(mockPlatformViewRegistry)
        .registerViewFactory(
            eq("plugins.flutter.dev/video_player_android"), any(PlatformVideoViewFactory.class));
  }

  @Test
  public void createsPlatformViewVideoPlayer() throws Exception {
    try (MockedStatic<PlatformViewVideoPlayer> mockedPlatformViewVideoPlayerStatic =
        mockStatic(PlatformViewVideoPlayer.class)) {
      mockedPlatformViewVideoPlayerStatic
          .when(() -> PlatformViewVideoPlayer.create(any(), any(), any(), any(), any(), any()))
          .thenReturn(mock(PlatformViewVideoPlayer.class));

      final CreationOptions options =
          new CreationOptions(
              "https://flutter.github.io/assets-for-api-docs/assets/videos/bee.mp4",
              null,
              new HashMap<>(),
              null, null, null, null);

      final long playerId = plugin.createForPlatformView(options);

      final LongSparseArray<VideoPlayer> videoPlayers = getVideoPlayers();
      assertTrue(videoPlayers.get(playerId) instanceof PlatformViewVideoPlayer);
    }
  }

  @Test
  public void createsTextureVideoPlayer() throws Exception {
    try (MockedStatic<TextureVideoPlayer> mockedTextureVideoPlayerStatic =
        mockStatic(TextureVideoPlayer.class)) {
      mockedTextureVideoPlayerStatic
          .when(() -> TextureVideoPlayer.create(any(), any(), any(), any(), any(), any(), any()))
          .thenReturn(mock(TextureVideoPlayer.class));

      final CreationOptions options =
          new CreationOptions(
              "https://flutter.github.io/assets-for-api-docs/assets/videos/bee.mp4",
              null,
              new HashMap<>(),
              null, null, null, null);

      final TexturePlayerIds ids = plugin.createForTextureView(options);

      final LongSparseArray<VideoPlayer> videoPlayers = getVideoPlayers();
      assertTrue(videoPlayers.get(ids.getPlayerId()) instanceof TextureVideoPlayer);
    }
  }

  /** A preload in flight for {@code uri}, as preloadIntoCache leaves it (no segment begun here). */
  @SuppressWarnings("unchecked")
  private ExactHlsSegmentDownloader preloadInFlight(String uri) throws Exception {
    ExactHlsSegmentDownloader downloader =
        spy(
            new ExactHlsSegmentDownloader(
                RuntimeEnvironment.getApplication(), new CacheDataSource.Factory(), uri, 1));
    Field field = VideoPlayerPlugin.class.getDeclaredField("preloadDownloadersByUri");
    field.setAccessible(true);
    ((Map<String, Downloader>) field.get(plugin)).put(uri, downloader);
    return downloader;
  }

  @Test
  public void cancelPreload_thenThePlayerPrepares_theDownloadGoesOnForIt() throws Exception {
    final String uri = "https://example.com/video.m3u8";
    final ExactHlsSegmentDownloader downloader = preloadInFlight(uri);

    when(downloader.hasBegunSegment()).thenReturn(true);

    plugin.cancelPreload(uri);
    assertFalse(downloader.isCanceled());
    Runnable stop = plugin.handOffPreload(uri);
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(VideoPlayerPlugin.HAND_OFF_MS));

    assertFalse(downloader.isCanceled());

    // The player leaves the video.
    stop.run();
    assertTrue(downloader.isCanceled());
  }

  @Test
  public void aRunningPreloadDartDidNotCancel_goesOnForThePlayer() throws Exception {
    final String uri = "https://example.com/launch.m3u8";
    final ExactHlsSegmentDownloader downloader = preloadInFlight(uri);
    when(downloader.hasBegunSegment()).thenReturn(true);

    assertNotNull(plugin.handOffPreload(uri));

    assertTrue(downloader.isHandedOff());
    assertFalse(downloader.isCanceled());
  }

  @Test
  public void aPreloadWithNoSegmentBegunAsThePlayerPrepares_isDropped() throws Exception {
    final String uri = "https://example.com/video.m3u8";
    final ExactHlsSegmentDownloader downloader = preloadInFlight(uri);

    plugin.cancelPreload(uri);
    assertNull(plugin.handOffPreload(uri));

    assertTrue(downloader.isCanceled());
  }

  @Test
  public void cancelPreload_withNoPlayerPreparing_stopsTheDownload() throws Exception {
    final String uri = "https://example.com/video.m3u8";
    final ExactHlsSegmentDownloader downloader = preloadInFlight(uri);

    plugin.cancelPreload(uri);
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(VideoPlayerPlugin.HAND_OFF_MS));

    assertTrue(downloader.isCanceled());
  }

  @Test
  public void preloadIntoCache_withDataSaverOn_answersWithoutDownloading() {
    // A metered network, with Data Saver on for this app.
    final ConnectivityManager connectivity = mock(ConnectivityManager.class);
    when(connectivity.isActiveNetworkMetered()).thenReturn(true);
    when(connectivity.getRestrictBackgroundStatus())
        .thenReturn(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED);
    final Context context = mock(Context.class);
    when(context.getSystemService(ConnectivityManager.class)).thenReturn(connectivity);
    final FlutterPlugin.FlutterPluginBinding binding = mock(FlutterPlugin.FlutterPluginBinding.class);
    when(binding.getApplicationContext()).thenReturn(context);
    when(binding.getTextureRegistry()).thenReturn(mockTextureRegistry);
    when(binding.getBinaryMessenger())
        .thenReturn(mock(io.flutter.plugin.common.BinaryMessenger.class));
    when(binding.getPlatformViewRegistry()).thenReturn(mockPlatformViewRegistry);
    final VideoPlayerPlugin dataSaverPlugin = new VideoPlayerPlugin();
    dataSaverPlugin.onAttachedToEngine(binding);
    dataSaverPlugin.setCacheOptions(new CacheOptionsMessage(true, "/cache", 1L << 30, 1L << 20));

    final Object[] answer = {null};
    dataSaverPlugin.preloadIntoCache(
        "https://example.com/video.m3u8",
        3,
        new HashMap<>(),
        (Result<Unit> result) -> {
          answer[0] = result;
          return Unit.INSTANCE;
        });

    // Answered successfully once the preload thread has checked Data Saver: the mock context has
    // no cache directory, so a download would have failed.
    for (int i = 0; i < 500 && answer[0] == null; i++) {
      shadowOf(Looper.getMainLooper()).idle();
      if (answer[0] == null) {
        try {
          Thread.sleep(10);
        } catch (InterruptedException e) {
          throw new AssertionError(e);
        }
      }
    }
    assertNotNull(answer[0]);
    assertEquals("Success(null)", answer[0].toString());
    verify(connectivity).getRestrictBackgroundStatus();
  }

  @Test
  public void readsTheLaunchVideoOnceTheAppsActivityAttachesOnly() {
    Context context = mock(Context.class);
    FlutterPlugin.FlutterPluginBinding engine = mock(FlutterPlugin.FlutterPluginBinding.class);
    when(engine.getApplicationContext()).thenReturn(context);
    when(engine.getTextureRegistry()).thenReturn(mockTextureRegistry);
    when(engine.getBinaryMessenger())
        .thenReturn(mock(io.flutter.plugin.common.BinaryMessenger.class));
    when(engine.getPlatformViewRegistry()).thenReturn(mockPlatformViewRegistry);
    VideoPlayerPlugin enginePlugin = new VideoPlayerPlugin();

    enginePlugin.onAttachedToEngine(engine);

    // An engine started in the background (a push message, a widget) has no activity.
    verify(context, after(300).never()).getFilesDir();

    Activity activity = mock(Activity.class);
    when(activity.getApplicationContext()).thenReturn(context);
    ActivityPluginBinding screen = mock(ActivityPluginBinding.class);
    when(screen.getActivity()).thenReturn(activity);

    enginePlugin.onAttachedToActivity(screen);
    enginePlugin.onAttachedToActivity(screen);

    verify(context, timeout(2000).atLeastOnce()).getFilesDir();
    verify(context, after(300).times(1)).getFilesDir();
  }

  @Test
  public void aLaunchDownloadBegunByTheActivity_isTakenByItsEngine() {
    Context context = mock(Context.class);
    when(context.getApplicationContext()).thenReturn(context);
    Activity activity = mock(Activity.class);
    when(activity.getApplicationContext()).thenReturn(context);

    VideoPlayerPlugin.warmUp(activity);
    verify(context, timeout(2000)).getFilesDir();

    ActivityPluginBinding screen = mock(ActivityPluginBinding.class);
    when(screen.getActivity()).thenReturn(activity);
    VideoPlayerPlugin enginePlugin = new VideoPlayerPlugin();
    enginePlugin.onAttachedToEngine(engineBinding(context));
    enginePlugin.onAttachedToActivity(screen);

    verify(context, after(300).times(1)).getFilesDir();
  }

  @Test
  public void theLaunchVideosPlayer_waitsForItsPlaylistsInTheCache() {
    try (MockedConstruction<FeedPlayerPool> pools = mockConstruction(FeedPlayerPool.class)) {
      VideoPlayerPlugin enginePlugin = new VideoPlayerPlugin();
      enginePlugin.onAttachedToEngine(engineBinding(RuntimeEnvironment.getApplication()));
      Map<String, Object> poolSetup = new HashMap<>();
      LaunchDownload.Video launch =
          new LaunchDownload.Video(
              "https://example.com/launch.m3u8", mock(ExactHlsSegmentDownloader.class), poolSetup);

      enginePlugin.takeOver(launch);
      shadowOf(Looper.getMainLooper()).idle();
      verify(pools.constructed().get(0), never()).loadAtLaunch(any(), any());

      launch.playlistsCached.complete(null);
      shadowOf(Looper.getMainLooper()).idle();
      verify(pools.constructed().get(0)).loadAtLaunch(launch.uri, poolSetup);
    }
  }

  // Posted, it waited behind the start of the app's Dart code, and Home showed the video's cover.
  @Test
  public void aLaunchVideoWithItsPlaylistsInTheCache_loadsAtOnce() {
    try (MockedConstruction<FeedPlayerPool> pools = mockConstruction(FeedPlayerPool.class)) {
      VideoPlayerPlugin enginePlugin = new VideoPlayerPlugin();
      enginePlugin.onAttachedToEngine(engineBinding(RuntimeEnvironment.getApplication()));
      Map<String, Object> poolSetup = new HashMap<>();
      LaunchDownload.Video launch =
          new LaunchDownload.Video(
              "https://example.com/launch.m3u8", mock(ExactHlsSegmentDownloader.class), poolSetup);
      launch.playlistsCached.complete(null);

      shadowOf(Looper.getMainLooper()).pause();
      enginePlugin.takeOver(launch);

      verify(pools.constructed().get(0)).loadAtLaunch(launch.uri, poolSetup);
    }
  }

  @Test
  public void theLaunchDownload_isHandedToThePlayerWhileItRuns() {
    VideoPlayerPlugin enginePlugin = new VideoPlayerPlugin();
    ExactHlsSegmentDownloader downloader = mock(ExactHlsSegmentDownloader.class);
    when(downloader.hasBegunSegment()).thenReturn(true);
    LaunchDownload.Video launch =
        new LaunchDownload.Video("https://example.com/launch.m3u8", downloader, null);

    enginePlugin.takeOver(launch);
    assertNotNull(enginePlugin.handOffPreload(launch.uri));
    verify(downloader).handOff();

    LaunchDownload.Video over = new LaunchDownload.Video(launch.uri, downloader, null);
    over.ended.complete(null);
    enginePlugin.takeOver(over);
    assertNull(enginePlugin.handOffPreload(launch.uri));
  }

  private FlutterPlugin.FlutterPluginBinding engineBinding(Context context) {
    FlutterPlugin.FlutterPluginBinding engine = mock(FlutterPlugin.FlutterPluginBinding.class);
    when(engine.getApplicationContext()).thenReturn(context);
    when(engine.getTextureRegistry()).thenReturn(mockTextureRegistry);
    when(engine.getBinaryMessenger())
        .thenReturn(mock(io.flutter.plugin.common.BinaryMessenger.class));
    when(engine.getPlatformViewRegistry()).thenReturn(mockPlatformViewRegistry);
    return engine;
  }

  @Test
  public void aBackgroundEngineThatEnds_leavesTheContextToTheAppsOwn() {
    // A home screen widget's task runs in an engine of its own, in the app's process.
    FlutterPlugin.FlutterPluginBinding task = engineBinding(RuntimeEnvironment.getApplication());
    VideoPlayerPlugin taskPlugin = new VideoPlayerPlugin();
    taskPlugin.onAttachedToEngine(task);

    taskPlugin.onDetachedFromEngine(task);

    assertNotNull(ApplicationContextHolder.get());
  }

  @Test
  public void makesTheBandwidthMeterAsTheAppsActivityAttaches() throws Exception {
    Field meter = SharedBandwidthMeter.class.getDeclaredField("meter");
    meter.setAccessible(true);
    meter.set(null, null);
    Context context = RuntimeEnvironment.getApplication();
    VideoPlayerPlugin enginePlugin = new VideoPlayerPlugin();
    enginePlugin.onAttachedToEngine(engineBinding(context));
    Activity activity = mock(Activity.class);
    when(activity.getApplicationContext()).thenReturn(context);
    ActivityPluginBinding screen = mock(ActivityPluginBinding.class);
    when(screen.getActivity()).thenReturn(activity);

    enginePlugin.onAttachedToActivity(screen);

    for (int i = 0; i < 200 && meter.get(null) == null; i++) Thread.sleep(10);
    assertNotNull(meter.get(null));
  }

  @Test
  public void textureVideoPlayerGetsItsSurfaceProducerFromVideoSurfaceProducers() {
    try (MockedStatic<TextureVideoPlayer> mockedTextureVideoPlayerStatic =
            mockStatic(TextureVideoPlayer.class);
        MockedStatic<VideoSurfaceProducers> mockedVideoSurfaceProducersStatic =
            mockStatic(VideoSurfaceProducers.class)) {
      mockedTextureVideoPlayerStatic
          .when(() -> TextureVideoPlayer.create(any(), any(), any(), any(), any(), any(), any()))
          .thenReturn(mock(TextureVideoPlayer.class));
      mockedVideoSurfaceProducersStatic
          .when(() -> VideoSurfaceProducers.create(mockTextureRegistry))
          .thenReturn(mockSurfaceProducer);

      final CreationOptions options =
          new CreationOptions(
              "https://flutter.github.io/assets-for-api-docs/assets/videos/bee.mp4",
              null,
              new HashMap<>(),
              null, null, null, null);

      plugin.createForTextureView(options);

      // VideoSurfaceProducers picks the producer that avoids the MediaTek Mali staircase.
      mockedVideoSurfaceProducersStatic.verify(
          () -> VideoSurfaceProducers.create(mockTextureRegistry));
    }
  }
}
