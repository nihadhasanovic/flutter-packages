// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.content.ContentResolver;
import android.content.Context;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.Clock;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.LoadControl;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.analytics.DefaultAnalyticsCollector;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.video.VideoFrameMetadataListener;
import androidx.media3.extractor.DefaultExtractorsFactory;
import io.flutter.view.TextureRegistry;
import java.util.Map;

/**
 * One player of the {@link FeedPlayerPool} and the Flutter texture it draws into for its whole
 * life. It has a playback thread of its own (a plain {@link ExoPlayer.Builder}), and is built like
 * the plugin's per-video players: same renderers and frame pacing, load control, track selection
 * and cache.
 *
 * <p>The surface is attached once and swapped only when Flutter replaces it: replacing a player's
 * surface blocks the calling thread, here the UI thread. A new video is prepared without {@code
 * stop()} in between, so the player keeps its decoder.
 *
 * <p>Every event carries the generation Dart gave the video, so Dart can drop events about a video
 * the player no longer holds. The first frame of a video is reported only once a frame prepared
 * after it reaches the surface: the texture shows the previous video until then.
 */
@UnstableApi
final class PooledPlayer
    implements Player.Listener, VideoFrameMetadataListener, TextureRegistry.SurfaceProducer.Callback {
  /** Receives the player's events on the main thread. */
  interface Events {
    void onEvent(@NonNull Map<String, Object> event);
  }

  /** How often a video ahead is looked at until it has loaded enough to be held. */
  private static final long HOLD_LOOK_INTERVAL_MS = 50;

  final int id;
  private final ExoPlayer player;
  private final TextureRegistry.SurfaceProducer surfaceProducer;
  private final Events events;
  private final Context context;
  private final DefaultMediaSourceFactory mediaSources;
  private final CustomAdaptiveTrackSelectionFactory trackSelections;
  private final VpmAnalyticsListener vpm;
  @Nullable private final RoleAwareLoadControl roleAwareLoadControl;
  private final FeedPlayerPool.Options options;

  private final Handler mainHandler = new Handler(Looper.getMainLooper());
  private final Runnable holdOnceLoaded = this::holdOnceLoaded;

  /** Holds this player's reads while the user is not on it and is on a video short of buffer. */
  private final HeldLoadGate heldLoads = new HeldLoadGate();

  /** The user is on this video, which is not playing yet ({@link #focus}). Main thread. */
  private boolean isFocused;

  /** The user is on this video: played or focused since its prepare, and not left. */
  private volatile boolean isOnScreen;

  /** The generation of the prepared video. Written on the main thread. */
  private volatile long generation = -1;

  /**
   * The generation whose frames the renderer is producing: set on the playback thread by a
   * message sent right after {@code prepare()}, so it changes exactly between the last frame of
   * the previous video and the first of this one.
   */
  private volatile long renderGeneration = -1;

  /** The last generation reported as on the surface. Playback thread. */
  private long reportedGeneration = -1;

  /** Set when the surface was replaced: the next frame is reported as a first frame again. */
  private volatile boolean surfaceReplaced;

  private long preparedAtMs;

  /** When play() was last called, for the "moving" event; 0 once it is sent. */
  private volatile long playRequestedNs;

  /** The last frame's presentation time. Playback thread. */
  private long lastPresentationUs = C.TIME_UNSET;
  private volatile boolean isReady;
  private boolean isStalled;
  private boolean hasFirstFrame;
  @Nullable private String fileName;
  /** The video's `mixWithOthers` option: its sound never takes audio focus (chat videos). */
  private boolean mixWithOthers;

  /** Its video left the feed's window ({@link #park}). Main thread. */
  private boolean isParked;

  /** Whether a video was ready on it: it keeps that one's decoders for the next. Main thread. */
  private boolean hasDecoders;

  /** A video without sound, or one only played muted, leaves the player without. Main thread. */
  private boolean hasSoundDecoder;

  /** Stopped ({@link #stop}) since its last prepare: idle on purpose. Main thread. */
  private boolean isStopped;

  /** It loads the clip that makes its decoders ahead ({@link #warmUp}). Main thread. */
  private boolean isWarmingUp;

  /** Stopped in the background with a video the feed counts as loaded. Main thread. */
  private boolean isStoppedInBackground;

  /**
   * The video got a new decoder as its first one hung. Once per video: one that is silent again may
   * only be slow, and is waited for.
   */
  private volatile boolean hasReplacedDecoder;

  /** Stops the preload that went on for this player's video, if one did. Main thread. */
  @Nullable private Runnable stopPreload;

  PooledPlayer(
      int id,
      @NonNull Context context,
      @NonNull TextureRegistry.SurfaceProducer surfaceProducer,
      @NonNull FeedPlayerPool.Options options,
      @NonNull AudioOutputWarmer audioOutput,
      @NonNull Events events) {
    this.id = id;
    this.context = context;
    this.surfaceProducer = surfaceProducer;
    this.options = options;
    this.events = events;
    mediaSources = new DefaultMediaSourceFactory(context, new DefaultExtractorsFactory());
    trackSelections =
        new CustomAdaptiveTrackSelectionFactory(
            "", null, options.loggerOptions, options.bufferOptions);
    final int[] loadControlMs = VideoPlayer.resolveLoadControlMs(options.bufferOptions);
    LoadControl loadControl =
        new DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                loadControlMs[0],
                loadControlMs[1],
                Math.toIntExact(options.bufferOptions.bufferForPlaybackMs),
                Math.toIntExact(options.bufferOptions.bufferForPlaybackAfterRebufferMs))
            .build();
    if (loadControlMs[2] > 0) {
      roleAwareLoadControl = new RoleAwareLoadControl(loadControl, loadControlMs[2] * 1000L);
      loadControl = roleAwareLoadControl;
    } else {
      roleAwareLoadControl = null;
    }
    // A plain builder: each pooled player gets its own playback thread, so a neighbour's new
    // decoder is never created on the thread that paces the playing video.
    player =
        new ExoPlayer.Builder(
                context,
                new FeedRenderersFactory(
                    context, /* givesUpOnHungDecoder= */ () -> !hasReplacedDecoder, audioOutput),
                mediaSources,
                new DefaultTrackSelector(context, trackSelections),
                loadControl,
                SharedBandwidthMeter.get(context),
                new DefaultAnalyticsCollector(Clock.DEFAULT))
            .setUsePlatformDiagnostics(false)
            .build();
    PlaybackMetrics.attach(player);
    vpm = new VpmAnalyticsListener("");
    player.addAnalyticsListener(vpm);
    player.addAnalyticsListener(
        new AnalyticsListener() {
          @Override
          public void onAudioDecoderInitialized(
              @NonNull EventTime eventTime, @NonNull String decoder, long atMs, long tookMs) {
            hasSoundDecoder = true;
          }

          @Override
          public void onAudioDecoderReleased(
              @NonNull EventTime eventTime, @NonNull String decoder) {
            hasSoundDecoder = false;
          }
        });
    player.addListener(this);
    player.addVideoFrameMetadataListener(this);
    player.setAudioAttributes(
        new AudioAttributes.Builder().setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
        /* handleAudioFocus= */ true);
    player.setAudioSessionId(audioOutput.sessionId());
    NetworkPriority.register(player);
    surfaceProducer.setCallback(this);
    player.setVideoSurface(surfaceProducer.getSurface());
  }

  long textureId() {
    return surfaceProducer.id();
  }

  /**
   * Loads {@code url}, paused: the player decodes and shows its first frame at once. {@code
   * bufferOptions} and {@code mixWithOthers} are the video's own, as a per-video player gets them.
   * {@code stopPreload} stops the preload that goes on for this video, if any: called once the
   * user leaves it.
   */
  void prepare(
      @NonNull String url,
      long generation,
      @NonNull VideoPlayerBufferOptions bufferOptions,
      boolean mixWithOthers,
      @Nullable Runnable stopPreload) {
    mainHandler.removeCallbacks(holdOnceLoaded);
    stopPreload();
    this.stopPreload = stopPreload;
    this.generation = generation;
    this.mixWithOthers = mixWithOthers;
    isParked = false;
    isStopped = false;
    isWarmingUp = false;
    isStoppedInBackground = false;
    hasReplacedDecoder = false;
    isReady = false;
    isOnScreen = false;
    isStalled = false;
    hasFirstFrame = false;
    preparedAtMs = SystemClock.elapsedRealtime();
    Uri uri = Uri.parse(url);
    fileName = uri.getLastPathSegment();
    vpm.setFile(fileName == null ? "" : fileName);
    if (Vpm.isEnabled()) Vpm.log("prepare id=" + fileName + " pool=" + id + " gen=" + generation);
    player.setPlayWhenReady(false);
    // The last video, left before it moved: this one's first frame, paused, is no move.
    playRequestedNs = 0;
    setFocused(false);
    if (roleAwareLoadControl != null) {
      roleAwareLoadControl.setLoadsUntilReady(true);
    }
    // The paused-player cap, the cache-aware track selection and the data source follow the video.
    int preloadCapMs = VideoPlayer.resolveLoadControlMs(bufferOptions)[2];
    if (roleAwareLoadControl != null && preloadCapMs > 0) {
      roleAwareLoadControl.setPreloadBufferUs(preloadCapMs * 1000L);
    }
    CacheDataSourceFactory cache =
        options.enableCache
            ? new CacheDataSourceFactory(
                context,
                options.maxCacheBytes,
                options.maxFileBytes,
                options.cacheDirectory,
                url,
                options.loggerOptions,
                options.httpHeaders)
            : null;
    if (cache != null) {
      // Its playlists and first segment are asked again if the user waits for them.
      cache.hedge(() -> this.generation == generation && !isReady, () -> isOnScreen);
    }
    trackSelections.setVideo(url, cache, bufferOptions);
    heldLoads.nextVideo();
    DataSource.Factory dataSources =
        heldLoads.wrap(
            cache != null ? cache : CountingDataSource.wrap(new DefaultDataSource.Factory(context)),
            url,
            /* isCached= */ spec -> cache != null && cache.isCached(spec));
    MediaSource.Factory sources =
        Util.inferContentType(uri) == C.CONTENT_TYPE_HLS
            ? new HlsMediaSource.Factory(dataSources)
                .setExtractorFactory(new SoundFormatFirst())
                .setLoadErrorHandlingPolicy(new OutageRetryPolicy())
                .setPlaylistParserFactory(new PlayedVariantFirst(context, cache, url))
            : mediaSources.setDataSourceFactory(dataSources);
    // No stop() in between: a player that goes straight to its next video keeps its decoder.
    player.setMediaSource(sources.createMediaSource(MediaItem.fromUri(uri)));
    // Not before: the player would read the last video's missing sound again.
    MissingSound.reset(player);
    player.prepare();
    // After setMediaSource: a read of the video before, woken here, ends once the player let it go.
    heldLoads.setHeld(false);
    NetworkPriority.setLeft(player, false);
    NetworkPriority.setPrepared(player);
    long marker = generation;
    player
        .createMessage((messageType, payload) -> renderGeneration = marker)
        .setLooper(player.getPlaybackLooper())
        .send();
  }

  void play() {
    if (Vpm.isEnabled()) {
      Vpm.log(
          "play id=" + fileName + " pool=" + id + " frame=" + hasFirstFrame
              + " state=" + player.getPlaybackState()
              + " bufMs=" + player.getTotalBufferedDuration()
              + " vol=" + player.getVolume());
    }
    playRequestedNs = System.nanoTime();
    isOnScreen = true;
    heldLoads.land();
    NetworkPriority.setLeft(player, false);
    setFocused(false);
    // Stopped in the background to free its decoder.
    if (player.getPlaybackState() == Player.STATE_IDLE) {
      player.prepare();
    }
    // Played to its end (not looping): plays again from the start, as video_player's play does.
    if (player.getPlaybackState() == Player.STATE_ENDED) {
      player.seekToDefaultPosition();
    }
    player.play();
    NetworkPriority.updateTurn();
  }

  void pause() {
    if (Vpm.isEnabled()) Vpm.log("pause id=" + fileName + " pool=" + id);
    // Played or focused, then paused: the user moved on from it.
    if (player.getPlayWhenReady() || isFocused) {
      leave();
    }
    isOnScreen = false;
    setFocused(false);
    player.pause();
  }

  /**
   * The user is on this video, which is not ready to play yet (the app plays it once it is): its
   * loads go first, as a playing video's do ({@link NetworkPriority}). Paused, it was one of
   * several players sharing the network with the previous video's segment, and showed its cover
   * meanwhile. Play, pause, park, prepare and stop end it.
   *
   * <p>With {@code plays}, the video starts by itself once it is ready, on the playback thread: it
   * moved about 50 ms later when the app was told first and then asked for it (Xiaomi 13 Lite).
   */
  void focus(boolean plays) {
    if (Vpm.isEnabled()) Vpm.log("focus id=" + fileName + " pool=" + id + " plays=" + plays);
    isOnScreen = true;
    heldLoads.land();
    NetworkPriority.setLeft(player, false);
    setFocused(true);
    prepareStoppedInBackground();
    if (plays) player.play();
    NetworkPriority.updateTurn();
  }

  /**
   * A video ahead plays at once on landing: once it has loaded what that takes, the rest of its
   * segment can wait. Held from its first frame, which can come before its sound, it had to load
   * that sound after the landing.
   */
  private void holdOnceLoaded() {
    if (player.getPlayWhenReady() || isFocused) return;
    if (NetworkPriority.isAheadShort(player)) {
      mainHandler.removeCallbacks(holdOnceLoaded);
      mainHandler.postDelayed(holdOnceLoaded, HOLD_LOOK_INTERVAL_MS);
      return;
    }
    hold();
  }

  /** The user is not on this video: it loads only while the one they are on has enough buffer. */
  private void hold() {
    heldLoads.setHeld(true);
    if (roleAwareLoadControl != null) {
      roleAwareLoadControl.setLoadsUntilReady(false);
    }
  }

  /** The user moved on from this video: its download closes until they come back to it. */
  private void leave() {
    mainHandler.removeCallbacks(holdOnceLoaded);
    stopPreload();
    heldLoads.leave();
    NetworkPriority.setLeft(player, true);
    if (roleAwareLoadControl != null) {
      roleAwareLoadControl.setLoadsUntilReady(false);
    }
  }

  private void stopPreload() {
    if (stopPreload == null) return;
    stopPreload.run();
    stopPreload = null;
  }

  private void setFocused(boolean focused) {
    if (isFocused == focused) return;
    isFocused = focused;
    if (roleAwareLoadControl != null) {
      roleAwareLoadControl.setFocused(focused);
    }
    NetworkPriority.setFocused(player, focused);
  }

  /**
   * The player's video left the feed's window: it pauses and loads no more of it, as a disposed
   * player stops, but keeps its decoder for the next video. The next prepare sets the cap again.
   */
  void park() {
    leave();
    isOnScreen = false;
    isParked = true;
    isStoppedInBackground = false;
    setFocused(false);
    player.pause();
    if (roleAwareLoadControl != null) {
      roleAwareLoadControl.setPreloadBufferUs(0);
    }
    // Takes the video out here: done as the next one is loaded, flushing the decoders kept that one
    // waiting for 25-58 ms (Xiaomi 13 Lite). The decoders and the frame on the surface stay.
    player.clearMediaItems();
    heldLoads.endVideo();
  }

  /** Whether it holds no video: it had none yet, or the last one was parked. */
  boolean isFree() {
    return player.getMediaItemCount() == 0;
  }

  /** The user is on its video, it loads one toward its first frame, or it makes its decoders. */
  boolean isBusy() {
    return isWarmingUp
        || player.getPlayWhenReady()
        || isFocused
        || (player.getPlaybackState() == Player.STATE_BUFFERING
            && !NetworkPriority.isLeft(player));
  }

  /**
   * Makes the decoders of a player that is free ahead, if it lacks one: they are made for a tenth
   * of a second of black and silence, and kept for its next video as a parked player's are. The
   * first video of a player took 190 ms longer from its data to its first frame than the ones after
   * it (Xiaomi 13 Lite, medians), and the first one opened after a launch or a return is always
   * one.
   */
  void warmUp() {
    if ((hasDecoders && hasSoundDecoder) || !isFree()) return;
    if (Vpm.isEnabled()) Vpm.log("warm up pool=" + id);
    isWarmingUp = true;
    isParked = true;
    isStopped = false;
    vpm.setFile("");
    // The clip's frame is none of the last video's, and no move.
    renderGeneration = -1;
    playRequestedNs = 0;
    // Its load is no neighbour's, which the playing video would yield to.
    NetworkPriority.setLeft(player, true);
    if (roleAwareLoadControl != null) {
      roleAwareLoadControl.setLoadsUntilReady(true);
      roleAwareLoadControl.setPreloadBufferUs(C.MICROS_PER_SECOND);
    }
    // Its last video looped: the clip was loaded five times over, until it filled a start's buffer.
    player.setRepeatMode(Player.REPEAT_MODE_OFF);
    player.setMediaSource(warmUpClip(context));
    player.prepare();
  }

  @VisibleForTesting
  @NonNull
  static MediaSource warmUpClip(@NonNull Context context) {
    // Not named .ts, though it is one: those are compressed in the APK, and no player can read them.
    Uri clip =
        new Uri.Builder()
            .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
            .authority(context.getPackageName())
            .appendPath(Integer.toString(R.raw.black_with_silence))
            .build();
    return new ProgressiveMediaSource.Factory(new DefaultDataSource.Factory(context))
        .createMediaSource(MediaItem.fromUri(clip));
  }

  private void endWarmUp() {
    if (Vpm.isEnabled()) Vpm.log("warm pool=" + id);
    isWarmingUp = false;
    // Had the clip none either, it is not tried again at every rest of the grid.
    hasSoundDecoder = true;
    park();
  }

  void seekTo(long positionMs) {
    player.seekTo(positionMs);
  }

  void setVolume(double volume) {
    float clamped = (float) Math.max(0.0, Math.min(1.0, volume));
    player.setVolume(clamped);
    // Muted video never takes audio focus, so it does not stop the user's music; unmuting takes it,
    // unless the video mixes with other sound, as a per-video player with mixWithOthers does.
    player.setAudioAttributes(
        player.getAudioAttributes(), /* handleAudioFocus= */ clamped > 0 && !mixWithOthers);
  }

  void setLooping(boolean looping) {
    player.setRepeatMode(looping ? Player.REPEAT_MODE_ALL : Player.REPEAT_MODE_OFF);
  }

  long[] position() {
    return new long[] {player.getCurrentPosition(), player.getBufferedPosition()};
  }

  boolean hasFirstFrame() {
    return hasFirstFrame;
  }

  /** Playing with its sound on: pausing it stops the sound. */
  boolean isPlayingWithSound() {
    return player.getPlayWhenReady() && player.getVolume() > 0;
  }

  /** Whether a sound of its video plays, or waits for more of the video. */
  boolean isSoundPlaying() {
    return isPlayingWithSound()
        && player.getAudioFormat() != null
        && player.getPlaybackState() != Player.STATE_ENDED
        && player.getPlaybackSuppressionReason() == Player.PLAYBACK_SUPPRESSION_REASON_NONE;
  }

  /** Frees the decoder and the buffered video, as in the background. The next play prepares again. */
  void stop() {
    stopPreload();
    // Free again: with the clip in it, it would make no decoders ahead after the return.
    if (isWarmingUp) player.clearMediaItems();
    isWarmingUp = false;
    hasDecoders = false;
    isStoppedInBackground = false;
    isOnScreen = false;
    setFocused(false);
    isStopped = true;
    player.stop();
    heldLoads.endVideo();
  }

  /**
   * {@link #stop} while the app is in the background. The feed still counts the video as loaded:
   * swiped to after the return, it stood on its frame until its player had started again.
   */
  void stopInBackground() {
    int state = player.getPlaybackState();
    // Stopped already by an earlier trim, it still loads again.
    boolean loadsAgain =
        isStoppedInBackground
            || (!isParked && (state == Player.STATE_BUFFERING || state == Player.STATE_READY));
    stop();
    isStoppedInBackground = loadsAgain;
  }

  /** Loads the video {@link #stopInBackground} stopped again, paused where it was. */
  void prepareStoppedInBackground() {
    if (!isStoppedInBackground) return;
    isStoppedInBackground = false;
    if (player.getPlaybackState() == Player.STATE_IDLE) player.prepare();
  }

  void release() {
    stopPreload();
    NetworkPriority.unregister(player);
    player.release();
    heldLoads.endVideo();
    surfaceProducer.release();
  }

  // --- Player.Listener (main thread) ---

  @Override
  public void onPlaybackStateChanged(int playbackState) {
    if (playbackState == Player.STATE_IDLE && isIdleByMistake()) {
      player.prepare();
      return;
    }
    if (playbackState == Player.STATE_READY) hasDecoders = true;
    if (isWarmingUp) {
      if (playbackState == Player.STATE_READY) endWarmUp();
      return;
    }
    if (playbackState == Player.STATE_READY) {
      NetworkPriority.updateTurn();
      reportReady();
      holdOnceLoaded();
    }
    // A parked player ends too, as its video is taken out.
    if (playbackState == Player.STATE_ENDED && !isParked) {
      // Not looping, the video played to its end: the texture players' "completed".
      if (Vpm.isEnabled()) Vpm.log("completed id=" + fileName + " pool=" + id);
      events.onEvent(event("completed"));
    }
    if (playbackState == Player.STATE_BUFFERING && hasFirstFrame && player.getPlayWhenReady()) {
      isStalled = true;
      if (Vpm.isEnabled()) Vpm.log("stall start id=" + fileName + " pool=" + id);
      Map<String, Object> event = event("buffering");
      event.put("value", true);
      events.onEvent(event);
    } else if (playbackState == Player.STATE_READY && isStalled) {
      isStalled = false;
      if (Vpm.isEnabled()) Vpm.log("stall end id=" + fileName + " pool=" + id);
      Map<String, Object> event = event("buffering");
      event.put("value", false);
      events.onEvent(event);
    }
  }

  /**
   * The last video can fail just as {@link #prepare} gives the player its next one. The player then
   * still looks busy, so it ignores the prepare, and falls idle with the next video unloaded and no
   * error. The state is read again: after an error handled here it is loading already.
   */
  private boolean isIdleByMistake() {
    return !isStopped
        && !isFree()
        && player.getPlayerError() == null
        && player.getPlaybackState() == Player.STATE_IDLE;
  }

  /**
   * The app may show the video and play it. Not from its first frame on: that would stand still in
   * place of the cover, which tells the user that the video still loads.
   */
  private void reportReady() {
    if (isReady) return;
    isReady = true;
    // As the plugin's texture players report it (TextureExoPlayerEventListener.sendInitialized).
    Map<String, Object> event = event("ready");
    event.put("durationMs", player.getDuration());
    VideoSize size = player.getVideoSize();
    // The display width: a video of non-square pixels is stored narrower or wider.
    float pixelRatio = size.pixelWidthHeightRatio;
    event.put(
        "width",
        size.width == 0 || pixelRatio <= 0 ? size.width : Math.max(1, Math.round(size.width * pixelRatio)));
    event.put("height", size.height);
    Format format = player.getVideoFormat();
    int rotation = 0;
    if (size.width != 0 && size.height != 0 && !surfaceProducer.handlesCropAndRotation() && format != null) {
      rotation = format.rotationDegrees % 90 == 0 ? format.rotationDegrees : 0;
    }
    event.put("rotation", rotation);
    events.onEvent(event);
  }

  @Override
  public void onIsPlayingChanged(boolean isPlaying) {
    if (Vpm.isEnabled()) {
      Vpm.log(
          "isPlaying=" + isPlaying + " id=" + fileName + " pool=" + id
              + " state=" + player.getPlaybackState()
              + " playWhenReady=" + player.getPlayWhenReady()
              + " suppressed=" + player.getPlaybackSuppressionReason());
    }
  }

  @Override
  public void onPlayerError(@NonNull PlaybackException error) {
    boolean isDecoderHung = error.getCause() instanceof PacedVideoFrames.HungDecoderException;
    // The next decoder needs a new surface: the hung one holds the old one.
    if (isDecoderHung) player.setVideoSurface(surfaceProducer.getForcedNewSurface());
    if (isWarmingUp) {
      // Not tried again at every rest of the grid: its next video makes its own.
      hasDecoders = true;
      endWarmUp();
      return;
    }
    if (isDecoderHung) {
      if (Vpm.isEnabled()) Vpm.log("decoder hung id=" + fileName + " pool=" + id);
      hasReplacedDecoder = true;
      // Loads the video again on a new decoder.
      player.prepare();
      return;
    }
    if (MissingSound.playWithout(player, error)) {
      if (Vpm.isEnabled()) Vpm.log("no sound in id=" + fileName + " pool=" + id);
      return;
    }
    if (Vpm.isEnabled()) {
      Vpm.log(
          "error code=" + error.errorCode + " msg=" + error.getMessage() + " id=" + fileName + " pool=" + id);
    }
    // The failed player let them go.
    hasDecoders = false;
    Map<String, Object> event = event("error");
    event.put("message", error.getErrorCodeName() + ": " + error.getMessage());
    events.onEvent(event);
  }

  private Map<String, Object> event(String type) {
    Map<String, Object> event = new java.util.HashMap<>();
    event.put("player", id);
    event.put("generation", generation);
    event.put("type", type);
    return event;
  }

  // --- VideoFrameMetadataListener (playback thread) ---

  @Override
  public void onVideoFrameAboutToBeRendered(
      long presentationTimeUs,
      long releaseTimeNs,
      @NonNull Format format,
      @Nullable MediaFormat mediaFormat) {
    long playNs = playRequestedNs;
    boolean isNewFrame = presentationTimeUs != lastPresentationUs;
    lastPresentationUs = presentationTimeUs;
    if (playNs != 0 && isNewFrame) {
      // The first new frame released after play (a paused player only draws its frame again, as
      // on a new surface): the video moves when it reaches the surface.
      playRequestedNs = 0;
      if (Vpm.isEnabled()) {
        long onSurfaceNs = releaseTimeNs - PacedVideoFrames.frameLatencyNs();
        Vpm.log("moving id=" + fileName + " pool=" + id + " sincePlayMs=" + (onSurfaceNs - playNs) / 1_000_000);
      }
      // The app holds the other players' loads until the video asked to play moves: a player
      // making its decoders meanwhile delayed it (play to moving p50/p90 113/210 ms against
      // 81/111 ms, Xiaomi 13 Lite).
      long movedGeneration = renderGeneration;
      if (movedGeneration >= 0) {
        mainHandler.post(
            () -> {
              Map<String, Object> event = event("moving");
              event.put("generation", movedGeneration);
              events.onEvent(event);
            });
      }
    }
    long shown = renderGeneration;
    if (shown < 0 || (shown == reportedGeneration && !surfaceReplaced)) return;
    reportedGeneration = shown;
    surfaceReplaced = false;
    // The pacing hands the frame to the surface one frame latency before its release time.
    long onSurfaceNs = releaseTimeNs - PacedVideoFrames.frameLatencyNs();
    long delayMs = Math.max(0, (onSurfaceNs - System.nanoTime() + 999_999) / 1_000_000);
    mainHandler.postDelayed(() -> onFirstFrameOnSurface(shown), delayMs);
  }

  private void onFirstFrameOnSurface(long shownGeneration) {
    if (shownGeneration != generation) return;
    hasFirstFrame = true;
    if (Vpm.isEnabled()) {
      Vpm.log(
          "firstFrame id=" + fileName + " sinceCreateMs=" + (SystemClock.elapsedRealtime() - preparedAtMs)
              + " pool=" + id);
    }
    events.onEvent(event("firstFrame"));
  }

  // --- SurfaceProducer.Callback (main thread) ---

  @Override
  public void onSurfaceAvailable() {
    surfaceReplaced = true;
    player.setVideoSurface(surfaceProducer.getSurface());
  }

  @Override
  public void onSurfaceCleanup() {
    // The new surface shows nothing until the next frame: Dart puts the poster back meanwhile.
    surfaceReplaced = true;
    hasFirstFrame = false;
    player.setVideoSurface(null);
    events.onEvent(event("surfaceLost"));
  }
}
