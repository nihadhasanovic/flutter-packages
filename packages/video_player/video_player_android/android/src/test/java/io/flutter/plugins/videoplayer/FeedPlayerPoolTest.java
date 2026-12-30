// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import android.content.ComponentCallbacks2;
import android.os.Looper;
import android.view.Surface;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.VideoSize;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.LoadControl;
import androidx.media3.exoplayer.PlayerMessage;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.hls.SampleQueueMappingException;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.source.SinglePeriodTimeline;
import androidx.media3.exoplayer.video.VideoFrameMetadataListener;
import io.flutter.plugin.common.BinaryMessenger;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel;
import io.flutter.plugin.common.StandardMethodCodec;
import io.flutter.view.TextureRegistry;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.MockedConstruction;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;

@RunWith(RobolectricTestRunner.class)
public class FeedPlayerPoolTest {
  private static final int PLAYERS = 3;

  private final List<ExoPlayer> players = new ArrayList<>();
  private final List<LoadControl> loadControls = new ArrayList<>();
  private final List<FeedRenderersFactory> renderers = new ArrayList<>();
  private MockedConstruction<ExoPlayer.Builder> builders;
  private FeedPlayerPool pool;
  private long generation;

  @Before
  public void setUp() {
    builders =
        mockConstruction(
            ExoPlayer.Builder.class,
            (builder, context) -> {
              renderers.add((FeedRenderersFactory) context.arguments().get(1));
              loadControls.add((LoadControl) context.arguments().get(4));
              ExoPlayer player = mock(ExoPlayer.class);
              when(player.getPlaybackState()).thenReturn(Player.STATE_IDLE);
              when(player.getAudioAttributes()).thenReturn(AudioAttributes.DEFAULT);
              when(player.getVideoSize()).thenReturn(VideoSize.UNKNOWN);
              when(player.getTrackSelectionParameters())
                  .thenReturn(TrackSelectionParameters.DEFAULT);
              PlayerMessage message = mock(PlayerMessage.class);
              // Runs at once, as if the playback thread had taken it.
              when(player.createMessage(any()))
                  .thenAnswer(
                      call -> {
                        call.<PlayerMessage.Target>getArgument(0).handleMessage(0, null);
                        return message;
                      });
              when(message.setLooper(any())).thenReturn(message);
              players.add(player);
              when(builder.setUsePlatformDiagnostics(anyBoolean())).thenReturn(builder);
              when(builder.build()).thenReturn(player);
            });
    pool = newPool(mock(BinaryMessenger.class));
    call("create", create());
  }

  private static final Surface NEW_SURFACE = mock(Surface.class);

  private static FeedPlayerPool newPool(BinaryMessenger messenger) {
    TextureRegistry textures = mock(TextureRegistry.class);
    when(textures.createSurfaceProducer())
        .thenAnswer(
            call -> {
              TextureRegistry.SurfaceProducer producer =
                  mock(TextureRegistry.SurfaceProducer.class);
              when(producer.getForcedNewSurface()).thenReturn(NEW_SURFACE);
              return producer;
            });
    return new FeedPlayerPool(
        RuntimeEnvironment.getApplication(), messenger, textures, url -> null);
  }

  private static Map<String, Object> create() {
    Map<String, Object> create = new HashMap<>();
    create.put("count", PLAYERS);
    create.put("maxCacheBytes", 1L << 20);
    create.put("maxFileBytes", 1L << 20);
    create.put("enableCache", false);
    create.put("buffer", buffer());
    return create;
  }

  @After
  public void tearDown() {
    pool.dispose();
    // The network sampler sees no players and stops, for the next test.
    Shadows.shadowOf(Looper.getMainLooper())
        .idleFor(NetworkPriority.SAMPLE_INTERVAL_MS, TimeUnit.MILLISECONDS);
    builders.close();
  }

  private static Map<String, Object> buffer() {
    Map<String, Object> buffer = new HashMap<>();
    for (String ms :
        new String[] {
          "minBufferMs",
          "maxBufferMs",
          "bufferForPlaybackMs",
          "bufferForPlaybackAfterRebufferMs",
          "minDurationForQualityIncreaseMs",
          "maxDurationForQualityDecreaseMs",
          "minDurationToRetainAfterDiscardMs",
          "maxWidthToDiscard",
          "maxHeightToDiscard"
        }) {
      buffer.put(ms, 1000);
    }
    buffer.put("bandwidthFraction", 0.85);
    buffer.put("bufferedFractionToLiveEdgeForQualityIncrease", 0.75);
    return buffer;
  }

  private void call(String method, Map<String, Object> arguments) {
    pool.onMethodCall(new MethodCall(method, arguments), mock(MethodChannel.Result.class));
  }

  private void call(String method, int player) {
    call(method, new HashMap<>(Map.of("player", player)));
  }

  private Map<String, Object> load(int player) {
    Map<String, Object> load = new HashMap<>();
    load.put("player", player);
    load.put("url", "https://example.com/" + player + ".m3u8");
    load.put("generation", generation++);
    load.put("buffer", buffer());
    return load;
  }

  /** The player draws a new frame after its play. */
  private void moves(int player) {
    ArgumentCaptor<VideoFrameMetadataListener> frames =
        ArgumentCaptor.forClass(VideoFrameMetadataListener.class);
    verify(players.get(player)).addVideoFrameMetadataListener(frames.capture());
    frames
        .getValue()
        .onVideoFrameAboutToBeRendered(
            40_000, System.nanoTime(), new Format.Builder().build(), null);
    Shadows.shadowOf(Looper.getMainLooper()).idle();
  }

  @Test
  public void backFromTheBackground_theVideosBesideThePlayingOneLoadAgain() {
    for (int player = 0; player < PLAYERS; player++) {
      call("prepare", load(player));
      when(players.get(player).getPlaybackState()).thenReturn(Player.STATE_READY);
    }
    call("park", 2);
    clearInvocations(players.get(1), players.get(2));

    pool.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND);
    for (ExoPlayer player : players) when(player.getPlaybackState()).thenReturn(Player.STATE_IDLE);
    pool.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND);
    verify(players.get(1), times(2)).stop();
    verify(players.get(1), never()).prepare();

    call("play", 0);
    verify(players.get(1), never()).prepare();
    moves(0);

    verify(players.get(1)).prepare();
    // Out of the feed's window: it loads nothing until it is given another video.
    verify(players.get(2), never()).prepare();
  }

  @Test
  public void onlyTheVideoTheUserWaitsForIsAskedAgain() {
    Map<String, Object> create = create();
    create.put("enableCache", true);
    create.put("cacheDirectory", "streaming");
    pool.dispose();
    players.clear();
    pool = newPool(mock(BinaryMessenger.class));
    call("create", create);
    try (MockedConstruction<CacheDataSourceFactory> caches =
        mockConstruction(CacheDataSourceFactory.class)) {
      call("prepare", load(1));
      ArgumentCaptor<BooleanSupplier> isStarting = ArgumentCaptor.forClass(BooleanSupplier.class);
      ArgumentCaptor<BooleanSupplier> isWaitedFor = ArgumentCaptor.forClass(BooleanSupplier.class);
      verify(caches.constructed().get(0)).hedge(isStarting.capture(), isWaitedFor.capture());
      BooleanSupplier starting = isStarting.getValue();
      BooleanSupplier waited = isWaitedFor.getValue();

      // A preload.
      assertTrue(starting.getAsBoolean());
      assertFalse(waited.getAsBoolean());
      call("play", 1);
      assertTrue(waited.getAsBoolean());
      call("pause", 1);
      assertFalse(waited.getAsBoolean());
      call("focus", 1);
      assertTrue(waited.getAsBoolean());
      call("park", 1);
      assertFalse(waited.getAsBoolean());
      call("focus", 1);
      pool.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND);
      assertFalse(waited.getAsBoolean());

      when(players.get(1).getPlaybackState()).thenReturn(Player.STATE_READY);
      listener(players.get(1)).onPlaybackStateChanged(Player.STATE_READY);
      assertFalse(starting.getAsBoolean());

      // The next video: the last one's loads are no longer asked again.
      call("prepare", load(1));
      assertFalse(starting.getAsBoolean());
    }
  }

  @Test
  public void anIdlePlayerPreparesAgain_onlyIfNothingStoppedItAndNothingFailed() {
    call("prepare", load(0));
    ExoPlayer player = players.get(0);
    Player.Listener listener = listener(player);
    when(player.getMediaItemCount()).thenReturn(1);
    clearInvocations(player);

    // The last video's failure left it idle.
    listener.onPlaybackStateChanged(Player.STATE_IDLE);
    verify(player).prepare();
    clearInvocations(player);

    // Its video failed: the app decides.
    when(player.getPlayerError()).thenReturn(mock(androidx.media3.exoplayer.ExoPlaybackException.class));
    listener.onPlaybackStateChanged(Player.STATE_IDLE);
    when(player.getPlayerError()).thenReturn(null);
    // Prepared again already, as after a hung decoder: the idle state is old news.
    when(player.getPlaybackState()).thenReturn(Player.STATE_BUFFERING);
    listener.onPlaybackStateChanged(Player.STATE_IDLE);
    // Stopped in the background.
    when(player.getPlaybackState()).thenReturn(Player.STATE_IDLE);
    pool.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND);
    listener.onPlaybackStateChanged(Player.STATE_IDLE);
    verify(player, never()).prepare();
  }

  @Test
  public void allPlayersSoundPlaysInOneSession() {
    int session = pool.audioOutput.sessionId();
    assertNotEquals(C.AUDIO_SESSION_ID_UNSET, session);
    for (ExoPlayer player : players) verify(player).setAudioSessionId(session);
  }

  // Back from the background, the app only plays it.
  @Test
  public void aVideoPlayedWithItsSoundKeepsTheOutputAwake() {
    ExoPlayer player = players.get(0);
    when(player.getPlayWhenReady()).thenReturn(true);
    call("play", 0);
    assertNull(pool.audioOutput.looper());

    when(player.getVolume()).thenReturn(1f);
    call("play", 0);
    Shadows.shadowOf(pool.audioOutput.looper()).idle();
    assertTrue(pool.audioOutput.isPlayingSilence());
  }

  // Asked for by a grid of videos, before there is a player.
  @Test
  public void theSoundOutputIsWokenAheadOfAVideo() {
    pool.dispose();
    players.clear();
    pool = newPool(mock(BinaryMessenger.class));
    assertNull(pool.audioOutput.looper());

    call("wakeSound", new HashMap<>());

    Shadows.shadowOf(pool.audioOutput.looper()).idle();
    assertTrue(pool.audioOutput.isPlayingSilence());
  }

  // The sound output is kept awake for as long: it costs a quarter of a small core.
  @Test
  public void soundPlaysOnlyWhileAVideoWithASoundTrackPlaysUnmuted() {
    ExoPlayer player = players.get(1);
    when(player.getPlayWhenReady()).thenReturn(true);
    when(player.getVolume()).thenReturn(1f);
    assertFalse(pool.isSoundPlaying());

    when(player.getAudioFormat()).thenReturn(new Format.Builder().build());
    assertTrue(pool.isSoundPlaying());

    when(player.getVolume()).thenReturn(0f);
    assertFalse(pool.isSoundPlaying());

    when(player.getVolume()).thenReturn(1f);
    when(player.getPlaybackState()).thenReturn(Player.STATE_ENDED);
    assertFalse(pool.isSoundPlaying());

    when(player.getPlaybackState()).thenReturn(Player.STATE_READY);
    when(player.getPlaybackSuppressionReason())
        .thenReturn(Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS);
    assertFalse(pool.isSoundPlaying());
  }

  // Left while the video on screen still loaded: the app only focuses it again, and plays it once
  // it is ready.
  @Test
  public void backFromTheBackground_theVideoOnScreenThatWasLoadingLoadsAgain() {
    call("prepare", load(0));
    when(players.get(0).getPlaybackState()).thenReturn(Player.STATE_BUFFERING);
    call("focus", 0);
    call("pause", 0);
    clearInvocations(players.get(0));

    pool.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND);
    when(players.get(0).getPlaybackState()).thenReturn(Player.STATE_IDLE);
    call("focus", 0);

    verify(players.get(0)).prepare();
  }

  @Test
  public void aParkedPlayer_isEmptyForItsNextVideoAndReportsNoEnd() {
    BinaryMessenger messenger = mock(BinaryMessenger.class);
    pool.dispose();
    players.clear();
    pool = newPool(messenger);
    call("create", create());
    call("prepare", load(0));
    ArgumentCaptor<Player.Listener> listener = ArgumentCaptor.forClass(Player.Listener.class);
    verify(players.get(0)).addListener(listener.capture());
    clearInvocations(messenger);

    call("park", 0);
    listener.getValue().onPlaybackStateChanged(Player.STATE_ENDED);

    verify(players.get(0)).clearMediaItems();
    verify(players.get(0), never()).stop();
    verify(messenger, never()).send(any(), any(), any());
  }

  /** The player makes its decoders ahead, and is empty again. */
  private void warmsUp(int player) {
    pool.warmUpNextPlayer();
    verify(players.get(player)).setMediaSource(any(ProgressiveMediaSource.class));
    verify(players.get(player)).prepare();
    when(players.get(player).getMediaItemCount()).thenReturn(1);
    // Asked once for each video the user can open.
    pool.warmUpNextPlayer();
    verify(players.get(player), never()).clearMediaItems();
  }

  @Test
  public void theNextPlayerMakesItsDecodersAhead_andReportsNothing() {
    BinaryMessenger messenger = mock(BinaryMessenger.class);
    pool.dispose();
    players.clear();
    pool = newPool(messenger);
    call("create", create());
    Player.Listener first = listener(players.get(0));
    clearInvocations(messenger);

    warmsUp(0);
    first.onPlaybackStateChanged(Player.STATE_BUFFERING);
    moves(0);
    first.onPlaybackStateChanged(Player.STATE_READY);
    verify(players.get(0)).clearMediaItems();
    when(players.get(0).getMediaItemCount()).thenReturn(0);
    first.onPlaybackStateChanged(Player.STATE_ENDED);

    // It keeps them for its next video, and the other players make theirs with their own.
    pool.warmUpNextPlayer();
    verify(players.get(0)).prepare();
    verify(players.get(0), never()).stop();
    verify(players.get(0), never()).play();
    for (int player = 1; player < PLAYERS; player++) verify(players.get(player), never()).prepare();
    assertEquals(List.of(), events(messenger));

    // Its next video is reported as any other.
    call("prepare", load(0));
    first.onPlaybackStateChanged(Player.STATE_READY);
    assertEquals(List.of("ready " + (generation - 1)), events(messenger));
  }

  @Test
  public void aPlayerWhoseDecodersWereFreedInTheBackgroundMakesThemAheadAgain() {
    call("prepare", load(0));
    madeSoundDecoder(0);
    listener(players.get(0)).onPlaybackStateChanged(Player.STATE_READY);
    call("park", 0);
    pool.warmUpNextPlayer();
    verify(players.get(0), times(1)).prepare();

    pool.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND);
    clearInvocations(players.get(0));
    warmsUp(0);
  }

  // Made only once the next video with sound is there, it holds up that one's first picture.
  @Test
  public void aPlayerWhoseLastVideoHadNoSoundMakesItsSoundDecoderAhead() {
    call("prepare", load(0));
    AnalyticsListener decoders = madeSoundDecoder(0);
    listener(players.get(0)).onPlaybackStateChanged(Player.STATE_READY);
    call("park", 0);
    call("prepare", load(0));
    decoders.onAudioDecoderReleased(mock(AnalyticsListener.EventTime.class), "aac");
    listener(players.get(0)).onPlaybackStateChanged(Player.STATE_READY);
    call("park", 0);

    clearInvocations(players.get(0));
    warmsUp(0);
  }

  @Test
  public void theClipOfAPlayerWhoseLastVideoLoopedDoesNotLoop() {
    call("prepare", load(0));
    call("setLooping", new HashMap<>(Map.of("player", 0, "looping", true)));
    call("park", 0);

    pool.warmUpNextPlayer();

    InOrder order = inOrder(players.get(0));
    order.verify(players.get(0)).setRepeatMode(Player.REPEAT_MODE_ALL);
    order.verify(players.get(0)).setRepeatMode(Player.REPEAT_MODE_OFF);
    order.verify(players.get(0)).setMediaSource(any(ProgressiveMediaSource.class));
  }

  // A fling begins on a tile, whose video is loaded for a tap and let go as the grid moves.
  @Test
  public void aPlayerWhoseVideoWasNeverReadyMakesItsDecodersAhead() {
    call("prepare", load(0));
    call("park", 0);

    pool.warmUpNextPlayer();
    verify(players.get(0), times(2)).prepare();
  }

  // A video beside the playing one is.
  @Test
  public void theAppLeftMeanwhile_theClipIsNotLoadedAgain() {
    pool.warmUpNextPlayer();
    when(players.get(0).getPlaybackState()).thenReturn(Player.STATE_BUFFERING);
    pool.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND);
    // Free, it can make its decoders ahead after the return.
    verify(players.get(0)).clearMediaItems();
    when(players.get(0).getPlaybackState()).thenReturn(Player.STATE_IDLE);

    call("prepare", load(1));
    call("play", 1);
    moves(1);

    verify(players.get(0), times(1)).prepare();
  }

  @Test
  public void theClipsFrameAndErrorAreNoneOfTheLastVideos() {
    BinaryMessenger messenger = mock(BinaryMessenger.class);
    pool.dispose();
    players.clear();
    pool = newPool(messenger);
    call("create", create());
    // Left before its first frame.
    call("prepare", load(0));
    call("park", 0);
    pool.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND);

    pool.warmUpNextPlayer();
    moves(0);
    listener(players.get(0))
        .onPlayerError(new PlaybackException("", null, PlaybackException.ERROR_CODE_DECODING_FAILED));

    assertEquals(List.of(), events(messenger));
    // Not tried again at every rest of the grid.
    pool.warmUpNextPlayer();
    verify(players.get(0), times(2)).prepare();
  }

  // The hung decoder holds the old one.
  @Test
  public void aDecoderThatHangsOnTheClipLeavesTheNextVideoANewSurface() {
    pool.warmUpNextPlayer();
    listener(players.get(0))
        .onPlayerError(
            new PlaybackException(
                "",
                new PacedVideoFrames.HungDecoderException(),
                PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK));

    verify(players.get(0)).setVideoSurface(NEW_SURFACE);
    verify(players.get(0), times(1)).prepare();
  }

  @Test
  public void aPlayerWhoseVideoFailedMakesItsDecodersAheadAgain() {
    call("prepare", load(0));
    listener(players.get(0))
        .onPlayerError(new PlaybackException("", null, PlaybackException.ERROR_CODE_DECODING_FAILED));
    call("park", 0);

    pool.warmUpNextPlayer();
    verify(players.get(0), times(2)).prepare();
  }

  @Test
  public void noPlayerMakesItsDecodersAheadWhileAVideoLoadsOrPlays() {
    ExoPlayer video = players.get(0);
    call("prepare", load(0));
    when(video.getMediaItemCount()).thenReturn(1);
    when(video.getPlaybackState()).thenReturn(Player.STATE_BUFFERING);
    pool.warmUpNextPlayer();

    when(video.getPlaybackState()).thenReturn(Player.STATE_READY);
    when(video.getPlayWhenReady()).thenReturn(true);
    pool.warmUpNextPlayer();
    verify(players.get(1), never()).prepare();

    // Left before it was ready, it loads no more.
    when(video.getPlaybackState()).thenReturn(Player.STATE_BUFFERING);
    call("pause", 0);
    when(video.getPlayWhenReady()).thenReturn(false);
    warmsUp(1);
  }

  // The neighbours' loads, held until the video landed on moves, were let go too soon.
  @Test
  public void aVideoLeftBeforeItMoved_theNextOnesFirstFrameIsNoMove() {
    BinaryMessenger messenger = mock(BinaryMessenger.class);
    pool.dispose();
    players.clear();
    pool = newPool(messenger);
    call("create", create());
    call("prepare", load(0));
    call("play", 0);
    call("prepare", load(0));
    clearInvocations(messenger);

    moves(0);

    assertEquals(List.of("firstFrame " + (generation - 1)), events(messenger));
  }

  // Asked for only once the app had heard that it was ready, it stood still for ~50 ms longer.
  @Test
  public void aFocusedVideoStartsByItself_onlyIfTheAppSaysSo() {
    call("prepare", load(0));
    clearInvocations(players.get(0));

    call("focus", new HashMap<>(Map.of("player", 0)));
    verify(players.get(0), never()).play();

    call("focus", new HashMap<>(Map.of("player", 0, "plays", true)));
    verify(players.get(0)).play();
  }

  @Test
  public void aVideoLoadsWithTheVolumeSentWithIt() {
    Map<String, Object> muted = load(1);
    muted.put("volume", 0.0);

    call("prepare", muted);

    InOrder order = inOrder(players.get(1));
    order.verify(players.get(1)).prepare();
    order.verify(players.get(1)).setVolume(0f);
  }

  // Its first frame can come before its sound: held from there, it had its sound to load on landing.
  @Test
  public void aVideoAheadLoadsUntilItCanPlay() {
    FeedPlayerPool feed = newPool(mock(BinaryMessenger.class));
    loadControls.clear();
    Map<String, Object> buffer = buffer();
    buffer.put("playingMinBufferMs", 2000);
    buffer.put("playingMaxBufferMs", 2000);
    Map<String, Object> create = create();
    create.put("buffer", buffer);
    players.clear();
    feed.onMethodCall(new MethodCall("create", create), mock(MethodChannel.Result.class));
    Map<String, Object> load = load(1);
    load.put("buffer", buffer);
    feed.onMethodCall(new MethodCall("prepare", load), mock(MethodChannel.Result.class));
    LoadControl loadControl = loadControls.get(1);
    loadControl.onPrepared(PlayerId.UNSET);

    moves(1);
    NetworkPriority.setForegroundStarvedForTest(true);
    assertTrue(loadControl.shouldContinueLoading(paused()));

    listener(players.get(1)).onPlaybackStateChanged(Player.STATE_READY);
    assertFalse(loadControl.shouldContinueLoading(paused()));
    NetworkPriority.setForegroundStarvedForTest(false);
    feed.dispose();
  }

  // Able to play from half a second on, it stood on landing where the sound output wanted more.
  @Test
  public void aVideoAheadLoadsUntilItsSoundCanStartToo() {
    FeedPlayerPool feed = newPool(mock(BinaryMessenger.class));
    loadControls.clear();
    players.clear();
    Map<String, Object> buffer = buffer();
    buffer.put("playingMinBufferMs", 2000);
    buffer.put("playingMaxBufferMs", 2000);
    Map<String, Object> create = create();
    create.put("buffer", buffer);
    feed.onMethodCall(new MethodCall("create", create), mock(MethodChannel.Result.class));
    Map<String, Object> load = load(1);
    load.put("buffer", buffer);
    feed.onMethodCall(new MethodCall("prepare", load), mock(MethodChannel.Result.class));
    LoadControl loadControl = loadControls.get(1);
    loadControl.onPrepared(PlayerId.UNSET);
    moves(1);
    NetworkPriority.setForegroundStarvedForTest(true);
    ExoPlayer player = players.get(1);
    when(player.getPlaybackState()).thenReturn(Player.STATE_READY);
    when(player.isLoading()).thenReturn(true);
    when(player.getTotalBufferedDuration()).thenReturn(500L);

    listener(player).onPlaybackStateChanged(Player.STATE_READY);
    Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS);
    NetworkPriority.setForegroundStarvedForTest(true);
    assertTrue(loadControl.shouldContinueLoading(paused()));

    when(player.getTotalBufferedDuration()).thenReturn(700L);
    Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS);
    NetworkPriority.setForegroundStarvedForTest(true);
    assertFalse(loadControl.shouldContinueLoading(paused()));
    NetworkPriority.setForegroundStarvedForTest(false);
    feed.dispose();
  }

  /** What the load control is asked about a paused player with little buffered. */
  private static LoadControl.Parameters paused() {
    Timeline timeline =
        new SinglePeriodTimeline(
            /* durationUs= */ 9_000_000,
            /* isSeekable= */ true,
            /* isDynamic= */ false,
            /* useLiveConfiguration= */ false,
            /* manifest= */ null,
            MediaItem.fromUri("https://example.com/1.m3u8"));
    return new LoadControl.Parameters(
        PlayerId.UNSET,
        timeline,
        new MediaSource.MediaPeriodId(timeline.getUidOfPeriod(0)),
        /* playbackPositionUs= */ 0,
        /* bufferedDurationUs= */ 100_000,
        /* playbackSpeed= */ 1f,
        /* playWhenReady= */ false,
        /* rebuffering= */ false,
        /* targetLiveOffsetUs= */ 0,
        /* lastRebufferRealtimeMs= */ 0);
  }

  // Its first frame alone would stand still in place of the cover, as if the video did not load.
  @Test
  public void aVideoIsReadyOnceItCanPlay() {
    BinaryMessenger messenger = mock(BinaryMessenger.class);
    players.clear();
    FeedPlayerPool feed = newPool(messenger);
    feed.onMethodCall(new MethodCall("create", create()), mock(MethodChannel.Result.class));
    Map<String, Object> load = load(1);
    load.put("generation", 7);
    feed.onMethodCall(new MethodCall("prepare", load), mock(MethodChannel.Result.class));
    ExoPlayer player = players.get(1);
    when(player.getPlaybackState()).thenReturn(Player.STATE_BUFFERING);
    when(player.getDuration()).thenReturn(9_000L);
    when(player.getVideoSize()).thenReturn(new VideoSize(720, 1280));

    moves(1);
    listener(player).onVideoSizeChanged(player.getVideoSize());
    assertEquals(List.of("firstFrame 7"), events(messenger));

    listener(player).onPlaybackStateChanged(Player.STATE_READY);
    assertEquals(List.of("firstFrame 7", "ready 7"), events(messenger));
    feed.dispose();
  }

  // It kept its player without a picture for up to a minute, and the videos after it.
  @Test
  public void aVideoWhoseDecoderHangsLoadsAgainOnANewSurface() {
    BinaryMessenger messenger = mock(BinaryMessenger.class);
    players.clear();
    FeedPlayerPool feed = newPool(messenger);
    feed.onMethodCall(new MethodCall("create", create()), mock(MethodChannel.Result.class));
    Map<String, Object> load = load(1);
    load.put("generation", 7);
    feed.onMethodCall(new MethodCall("prepare", load), mock(MethodChannel.Result.class));
    ExoPlayer player = players.get(1);
    FeedRenderersFactory factory = renderers.get(renderers.size() - PLAYERS + 1);
    assertTrue(factory.givesUpOnHungDecoder.getAsBoolean());
    PlaybackException hung =
        new PlaybackException(
            "",
            new PacedVideoFrames.HungDecoderException(),
            PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK);

    listener(player).onPlayerError(hung);

    InOrder order = inOrder(player);
    order.verify(player).prepare();
    order.verify(player).setVideoSurface(NEW_SURFACE);
    order.verify(player).prepare();
    assertEquals(List.of(), events(messenger));

    // Once: silent again, the decoder may only be slow.
    assertFalse(factory.givesUpOnHungDecoder.getAsBoolean());
    feed.onMethodCall(new MethodCall("prepare", load(1)), mock(MethodChannel.Result.class));
    assertTrue(factory.givesUpOnHungDecoder.getAsBoolean());
    feed.dispose();
  }

  // Recorded without sound: it stayed on its cover for good.
  @Test
  public void aVideoWithoutTheSoundItsPlaylistNamesLoadsAgainWithoutIt() {
    BinaryMessenger messenger = mock(BinaryMessenger.class);
    players.clear();
    FeedPlayerPool feed = newPool(messenger);
    feed.onMethodCall(new MethodCall("create", create()), mock(MethodChannel.Result.class));
    feed.onMethodCall(new MethodCall("prepare", load(1)), mock(MethodChannel.Result.class));
    ExoPlayer player = players.get(1);
    verify(player, never()).setTrackSelectionParameters(any());

    listener(player)
        .onPlayerError(
            new PlaybackException(
                "",
                new SampleQueueMappingException(MimeTypes.AUDIO_AAC),
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED));

    ArgumentCaptor<TrackSelectionParameters> tracks =
        ArgumentCaptor.forClass(TrackSelectionParameters.class);
    verify(player).setTrackSelectionParameters(tracks.capture());
    assertTrue(tracks.getValue().disabledTrackTypes.contains(C.TRACK_TYPE_AUDIO));
    verify(player, times(2)).prepare();
    assertEquals(List.of(), events(messenger));

    // The player's next video has its sound, and the last one is gone by then.
    when(player.getTrackSelectionParameters()).thenReturn(tracks.getValue());
    clearInvocations(player);
    feed.onMethodCall(new MethodCall("prepare", load(1)), mock(MethodChannel.Result.class));
    InOrder order = inOrder(player);
    order.verify(player).setMediaSource(any());
    order.verify(player).setTrackSelectionParameters(tracks.capture());
    order.verify(player).prepare();
    assertFalse(tracks.getValue().disabledTrackTypes.contains(C.TRACK_TYPE_AUDIO));
    feed.dispose();
  }

  // Stored narrower than it is shown, it would be stretched.
  @Test
  public void aVideoOfNonSquarePixelsReportsTheWidthItIsShownAt() {
    BinaryMessenger messenger = mock(BinaryMessenger.class);
    players.clear();
    FeedPlayerPool feed = newPool(messenger);
    feed.onMethodCall(new MethodCall("create", create()), mock(MethodChannel.Result.class));
    feed.onMethodCall(new MethodCall("prepare", load(1)), mock(MethodChannel.Result.class));
    when(players.get(1).getVideoSize()).thenReturn(new VideoSize(360, 640, 1.5f));

    listener(players.get(1)).onPlaybackStateChanged(Player.STATE_READY);

    ArgumentCaptor<ByteBuffer> message = ArgumentCaptor.forClass(ByteBuffer.class);
    verify(messenger).send(eq(FeedPlayerPool.CHANNEL), message.capture(), any());
    message.getValue().rewind();
    Map<String, Object> ready =
        StandardMethodCodec.INSTANCE.decodeMethodCall(message.getValue()).arguments();
    assertEquals(540, ready.get("width"));
    assertEquals(640, ready.get("height"));
    feed.dispose();
  }

  // --- The video the app saved for its first screen, loaded before Dart asks for it. ---

  private static final String LAUNCH_URL = "https://example.com/launch.m3u8";

  /** A create call that brings {@code url}, as Dart's first video of a launch does. */
  private static Map<String, Object> createWith(String url, long generation) {
    Map<String, Object> load = new HashMap<>();
    load.put("url", url);
    load.put("generation", generation);
    load.put("buffer", buffer());
    load.put("mixWithOthers", true);
    load.put("volume", 1.0);
    Map<String, Object> create = create();
    create.put("prepare", load);
    return create;
  }

  /** The prepare Dart sends once that call has answered. */
  @SuppressWarnings("unchecked")
  private static Map<String, Object> loadOf(Map<String, Object> create) {
    Map<String, Object> load = new HashMap<>((Map<String, Object>) create.get("prepare"));
    load.put("player", 0);
    return load;
  }

  /** The setup a launch before this one saved with its create call. */
  private Map<String, Object> savedSetup() throws InterruptedException {
    FeedPlayerPool before = newPool(mock(BinaryMessenger.class));
    before.onMethodCall(
        new MethodCall("create", createWith("https://example.com/before.m3u8", 0)),
        mock(MethodChannel.Result.class));
    before.dispose();
    players.clear();
    Map<String, Object> setup = null;
    for (int i = 0; i < 200 && setup == null; i++) {
      Thread.sleep(10);
      setup = FeedPlayerPool.readSetup(RuntimeEnvironment.getApplication());
    }
    return setup;
  }

  /** The events a pool sent to Dart, as "type generation". */
  private static List<String> events(BinaryMessenger messenger) {
    ArgumentCaptor<ByteBuffer> messages = ArgumentCaptor.forClass(ByteBuffer.class);
    verify(messenger, atLeast(0)).send(eq(FeedPlayerPool.CHANNEL), messages.capture(), any());
    List<String> events = new ArrayList<>();
    for (ByteBuffer message : messages.getAllValues()) {
      message.rewind();
      Map<String, Object> event =
          StandardMethodCodec.INSTANCE.decodeMethodCall(message).arguments();
      events.add(event.get("type") + " " + event.get("generation"));
    }
    return events;
  }

  private AnalyticsListener madeSoundDecoder(int player) {
    ArgumentCaptor<AnalyticsListener> listener = ArgumentCaptor.forClass(AnalyticsListener.class);
    verify(players.get(player), atLeastOnce()).addAnalyticsListener(listener.capture());
    listener
        .getValue()
        .onAudioDecoderInitialized(mock(AnalyticsListener.EventTime.class), "aac", 0, 0);
    return listener.getValue();
  }

  private static Player.Listener listener(ExoPlayer player) {
    ArgumentCaptor<Player.Listener> listener = ArgumentCaptor.forClass(Player.Listener.class);
    verify(player).addListener(listener.capture());
    return listener.getValue();
  }

  private void launchVideoIsReady() {
    when(players.get(0).getVideoSize()).thenReturn(new VideoSize(720, 1280));
    listener(players.get(0)).onPlaybackStateChanged(Player.STATE_READY);
    moves(0);
  }

  @Test
  public void theLaunchVideo_isTakenOverWithWhatDartMissed() throws InterruptedException {
    Map<String, Object> setup = savedSetup();
    BinaryMessenger messenger = mock(BinaryMessenger.class);
    FeedPlayerPool launch = newPool(messenger);
    MethodChannel.Result result = mock(MethodChannel.Result.class);

    launch.loadAtLaunch(LAUNCH_URL, setup);
    verify(players.get(0)).prepare();
    verify(players.get(0)).setVolume(0f);
    launchVideoIsReady();
    assertEquals(List.of(), events(messenger));

    Map<String, Object> create = createWith(LAUNCH_URL, 7);
    launch.onMethodCall(new MethodCall("create", create), result);
    assertEquals(PLAYERS, players.size());
    // Dart does not know yet which player holds the video.
    assertEquals(List.of(), events(messenger));

    launch.onMethodCall(new MethodCall("prepare", loadOf(create)), result);

    assertEquals(List.of("ready 7", "firstFrame 7"), events(messenger));
    verify(players.get(0), times(1)).prepare();
    verify(players.get(0)).setVolume(1f);

    // What it tells from here on goes straight to Dart.
    listener(players.get(0)).onPlaybackStateChanged(Player.STATE_ENDED);
    assertEquals("completed 7", events(messenger).get(2));
    launch.dispose();
  }

  @Test
  public void anotherFirstVideo_loadsInTheLaunchVideosPlace() throws InterruptedException {
    Map<String, Object> setup = savedSetup();
    BinaryMessenger messenger = mock(BinaryMessenger.class);
    FeedPlayerPool launch = newPool(messenger);
    launch.loadAtLaunch(LAUNCH_URL, setup);
    launchVideoIsReady();

    Map<String, Object> create = createWith("https://example.com/other.m3u8", 0);
    launch.onMethodCall(new MethodCall("create", create), mock(MethodChannel.Result.class));
    launch.onMethodCall(new MethodCall("prepare", loadOf(create)), mock(MethodChannel.Result.class));

    assertEquals(PLAYERS, players.size());
    verify(players.get(0), times(2)).prepare();
    assertEquals(List.of(), events(messenger));
    launch.dispose();
  }

  @Test
  public void aLaunchVideoThatFailed_loadsAgain() throws InterruptedException {
    Map<String, Object> setup = savedSetup();
    BinaryMessenger messenger = mock(BinaryMessenger.class);
    FeedPlayerPool launch = newPool(messenger);
    launch.loadAtLaunch(LAUNCH_URL, setup);
    listener(players.get(0))
        .onPlayerError(
            new PlaybackException(
                "no network", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED));

    launch.onMethodCall(
        new MethodCall("create", createWith(LAUNCH_URL, 0)), mock(MethodChannel.Result.class));

    verify(players.get(0), times(2)).prepare();
    assertEquals(List.of(), events(messenger));
    launch.dispose();
  }

  @Test
  public void newSettings_makeTheLaunchPlayerAgain() throws InterruptedException {
    Map<String, Object> setup = savedSetup();
    FeedPlayerPool launch = newPool(mock(BinaryMessenger.class));
    launch.loadAtLaunch(LAUNCH_URL, setup);

    Map<String, Object> create = createWith(LAUNCH_URL, 0);
    create.put("maxFileBytes", 2L << 20);
    launch.onMethodCall(new MethodCall("create", create), mock(MethodChannel.Result.class));

    verify(players.get(0)).release();
    assertEquals(1 + PLAYERS, players.size());
    verify(players.get(1)).prepare();
    launch.dispose();
  }

  // The options follow the segment length of each launch's first video.
  @Test
  public void otherBufferOptions_keepTheLaunchVideo() throws InterruptedException {
    Map<String, Object> setup = savedSetup();
    FeedPlayerPool launch = newPool(mock(BinaryMessenger.class));
    launch.loadAtLaunch(LAUNCH_URL, setup);

    Map<String, Object> create = createWith(LAUNCH_URL, 0);
    Map<String, Object> longer = buffer();
    longer.put("maxBufferMs", 3000);
    create.put("buffer", longer);
    launch.onMethodCall(new MethodCall("create", create), mock(MethodChannel.Result.class));

    verify(players.get(0), never()).release();
    verify(players.get(0), times(1)).prepare();
    assertEquals(PLAYERS, players.size());
    launch.dispose();
  }

  // Left while the app starts: the trim stops the launch video and frees its surface.
  @Test
  public void aLaunchVideoStoppedInTheBackground_loadsAgain() throws InterruptedException {
    Map<String, Object> setup = savedSetup();
    BinaryMessenger messenger = mock(BinaryMessenger.class);
    FeedPlayerPool launch = newPool(messenger);
    launch.loadAtLaunch(LAUNCH_URL, setup);
    launchVideoIsReady();

    launch.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND);
    Map<String, Object> create = createWith(LAUNCH_URL, 7);
    launch.onMethodCall(new MethodCall("create", create), mock(MethodChannel.Result.class));
    launch.onMethodCall(new MethodCall("prepare", loadOf(create)), mock(MethodChannel.Result.class));

    verify(players.get(0), times(2)).prepare();
    assertEquals(PLAYERS, players.size());
    assertEquals(List.of(), events(messenger));
    launch.dispose();
  }

  /** What the pool answered Dart's "launch" call. */
  @SuppressWarnings("unchecked")
  private static Map<String, Object> launchOf(MethodChannel.Result result) {
    ArgumentCaptor<Object> launch = ArgumentCaptor.forClass(Object.class);
    verify(result).success(launch.capture());
    return (Map<String, Object>) launch.getValue();
  }

  @Test
  public void dartToldOfTheLaunchVideo_takesItWithoutACreateCall() throws InterruptedException {
    Map<String, Object> setup = savedSetup();
    BinaryMessenger messenger = mock(BinaryMessenger.class);
    FeedPlayerPool launch = newPool(messenger);
    MethodChannel.Result told = mock(MethodChannel.Result.class);
    launch.onMethodCall(new MethodCall("launch", null), told);
    verify(told, never()).success(any());

    launch.loadAtLaunch(LAUNCH_URL, setup);

    Map<String, Object> video = launchOf(told);
    assertEquals(LAUNCH_URL, video.get("url"));
    assertEquals(setup, video.get("setup"));
    assertEquals(PLAYERS, ((List<?>) video.get("textures")).size());
    assertEquals(PLAYERS, players.size());
    launchVideoIsReady();
    assertEquals(
        List.of("ready " + Long.MAX_VALUE, "firstFrame " + Long.MAX_VALUE), events(messenger));

    Map<String, Object> load = loadOf(createWith(LAUNCH_URL, 7));
    launch.onMethodCall(new MethodCall("prepare", load), mock(MethodChannel.Result.class));

    // Again with Dart's number: one that came as Dart took the video over was lost otherwise.
    assertEquals(List.of("ready 7", "firstFrame 7"), events(messenger).subList(2, 4));
    verify(players.get(0), times(1)).prepare();
    verify(players.get(0)).setVolume(1f);
    launch.dispose();
  }

  @Test
  public void dartToldOfTheLaunchVideo_loadsAnotherInItsPlace() throws InterruptedException {
    Map<String, Object> setup = savedSetup();
    FeedPlayerPool launch = newPool(mock(BinaryMessenger.class));
    launch.loadAtLaunch(LAUNCH_URL, setup);
    launch.onMethodCall(new MethodCall("launch", null), mock(MethodChannel.Result.class));

    Map<String, Object> load = loadOf(createWith("https://example.com/other.m3u8", 0));
    launch.onMethodCall(new MethodCall("prepare", load), mock(MethodChannel.Result.class));

    verify(players.get(0), times(2)).prepare();
    launch.dispose();
  }

  // Without a create call nothing else brings them: each launch kept those of an old one.
  @Test
  public void newBufferOptions_reachTheNextLaunchWithoutACreateCall() throws InterruptedException {
    Map<String, Object> setup = savedSetup();
    FeedPlayerPool launch = newPool(mock(BinaryMessenger.class));
    launch.loadAtLaunch(LAUNCH_URL, setup);
    launch.onMethodCall(new MethodCall("launch", null), mock(MethodChannel.Result.class));

    Map<String, Object> load = loadOf(createWith(LAUNCH_URL, 0));
    Map<String, Object> newBuffer = buffer();
    newBuffer.put("playingMaxBufferMs", 12_345);
    load.put("buffer", newBuffer);
    launch.onMethodCall(new MethodCall("prepare", load), mock(MethodChannel.Result.class));

    Map<String, Object> expected = new HashMap<>(setup);
    expected.put("buffer", newBuffer);
    Map<String, Object> next = null;
    for (int i = 0; i < 200 && !expected.equals(next); i++) {
      Thread.sleep(10);
      next = FeedPlayerPool.readSetup(RuntimeEnvironment.getApplication());
    }
    assertEquals(expected, next);
    launch.dispose();
  }

  @Test
  public void aLaunchVideoDartWasToldOf_failsWhenStoppedInTheBackground()
      throws InterruptedException {
    Map<String, Object> setup = savedSetup();
    BinaryMessenger messenger = mock(BinaryMessenger.class);
    FeedPlayerPool launch = newPool(messenger);
    launch.loadAtLaunch(LAUNCH_URL, setup);
    launch.onMethodCall(new MethodCall("launch", null), mock(MethodChannel.Result.class));

    launch.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND);
    assertEquals(List.of("error " + Long.MAX_VALUE), events(messenger));

    Map<String, Object> load = loadOf(createWith(LAUNCH_URL, 0));
    launch.onMethodCall(new MethodCall("prepare", load), mock(MethodChannel.Result.class));
    verify(players.get(0), times(2)).prepare();
    launch.dispose();
  }

  @Test
  public void withoutALaunchVideo_dartIsToldSoWhenItCreatesThePlayers() {
    FeedPlayerPool launch = newPool(mock(BinaryMessenger.class));
    MethodChannel.Result told = mock(MethodChannel.Result.class);
    launch.onMethodCall(new MethodCall("launch", null), told);

    launch.onMethodCall(
        new MethodCall("create", createWith(LAUNCH_URL, 0)), mock(MethodChannel.Result.class));

    assertNull(launchOf(told));
    launch.dispose();
  }

  @Test
  public void anAppLeftBeforeItsLaunchVideoCame_loadsNothing() throws InterruptedException {
    Map<String, Object> setup = savedSetup();
    FeedPlayerPool launch = newPool(mock(BinaryMessenger.class));

    launch.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN);
    launch.loadAtLaunch(LAUNCH_URL, setup);

    assertEquals(List.of(), players);
    launch.dispose();
  }

  @Test
  public void aSetupItCannotUse_loadsNothingAtLaunch() {
    FeedPlayerPool launch = newPool(mock(BinaryMessenger.class));
    players.clear();

    launch.loadAtLaunch(LAUNCH_URL, new HashMap<>());
    launch.onMethodCall(
        new MethodCall("create", createWith(LAUNCH_URL, 0)), mock(MethodChannel.Result.class));

    assertEquals(PLAYERS, players.size());
    verify(players.get(0), times(1)).prepare();
    launch.dispose();
  }

  @Test
  public void aDamagedSetupFile_isNoSetup() throws Exception {
    Files.write(
        new File(RuntimeEnvironment.getApplication().getFilesDir(), FeedPlayerPool.SETUP_FILE_NAME)
            .toPath(),
        new byte[] {13, 5, 7, 99});

    assertNull(FeedPlayerPool.readSetup(RuntimeEnvironment.getApplication()));
  }
}
