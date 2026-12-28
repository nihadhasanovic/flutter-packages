// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.res.Configuration;
import android.util.AtomicFile;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.media3.common.util.UnstableApi;
import io.flutter.plugin.common.BinaryMessenger;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel;
import io.flutter.plugin.common.StandardMessageCodec;
import io.flutter.view.TextureRegistry;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The feeds' players: a few {@link PooledPlayer}s kept for the app's life, each with its own
 * playback thread and its own Flutter texture, so starting a video creates no player, no texture
 * and no decoder. Dart decides which video each player holds (channel {@value #CHANNEL}); every
 * method runs on the main thread and only posts to the players' playback threads.
 */
@UnstableApi
final class FeedPlayerPool implements MethodChannel.MethodCallHandler, ComponentCallbacks2 {
  static final String CHANNEL = "buzzer/feed_player_pool";

  private static final String TAG = "FeedPlayerPool";

  /** In the app's files folder: the last create call, without its video ({@link #setupOf}). */
  @VisibleForTesting static final String SETUP_FILE_NAME = "feed_player_pool.bin";

  /** The number of the video {@link #loadAtLaunch} loads, until Dart gives it its own. */
  private static final long LAUNCH_GENERATION = Long.MAX_VALUE;

  /** What every pooled player shares; the per-video buffer options come with each prepare. */
  static final class Options {
    long maxCacheBytes;
    long maxFileBytes;
    String cacheDirectory;
    boolean enableCache;
    Map<String, String> httpHeaders = Collections.emptyMap();
    VideoPlayerBufferOptions bufferOptions;
    final VideoPlayerLoggerOptions loggerOptions =
        new VideoPlayerLoggerOptions(false, false, false, false);
  }

  private final Context context;
  private final TextureRegistry textures;
  /**
   * Told each URL a player is about to load, so a running preload of it can go on for it. Returns
   * what stops that preload once the player leaves the video, or null.
   */
  private final Function<String, Runnable> takePreload;
  private final MethodChannel channel;
  private final List<PooledPlayer> players = new ArrayList<>();
  @VisibleForTesting final AudioOutputWarmer audioOutput;

  /** The player last asked to play and not parked since, or -1: kept through a memory trim. */
  private int focusedPlayer = -1;

  /**
   * The generation the first player loaded with the pool's creation, until Dart's own prepare of
   * it arrives (skipped), or -1.
   */
  private long loadedWithCreate = -1;

  /** The video {@link #loadAtLaunch} loaded and its setup, until Dart has it or loads another. */
  @Nullable private String launchUrl;

  @Nullable private Map<String, Object> launchSetup;

  /** The setup in {@link #setupFile}, or null while unknown. */
  @Nullable private Map<String, Object> savedSetup;

  /** What the first player told about that video before Dart had it. */
  private final List<Map<String, Object>> launchEvents = new ArrayList<>();

  /** Dart's number for that video, or -1 until Dart has it. */
  private long launchVideoGeneration = -1;

  /** Dart's "launch" call, until there is a launch video or Dart creates the players itself. */
  @Nullable private MethodChannel.Result launchResult;

  /** Whether the app left the screen since it started. */
  private boolean wasLeft;

  /** Whether Dart was told of the launch video and hears its events. */
  private boolean isLaunchVideoTold;

  FeedPlayerPool(
      @NonNull Context context,
      @NonNull BinaryMessenger messenger,
      @NonNull TextureRegistry textures,
      @NonNull Function<String, Runnable> takePreload) {
    this.context = context;
    this.textures = textures;
    this.takePreload = takePreload;
    audioOutput = new AudioOutputWarmer(context, this::isSoundPlaying);
    channel = new MethodChannel(messenger, CHANNEL);
    channel.setMethodCallHandler(this);
    context.registerComponentCallbacks(this);
  }

  void dispose() {
    channel.setMethodCallHandler(null);
    context.unregisterComponentCallbacks(this);
    audioOutput.dispose();
    releasePlayers();
  }

  private void releasePlayers() {
    for (PooledPlayer player : players) {
      player.release();
    }
    players.clear();
    forgetLaunchVideo();
  }

  @Override
  public void onMethodCall(@NonNull MethodCall call, @NonNull MethodChannel.Result result) {
    if (call.method.equals("create")) {
      result.success(create(call));
      return;
    }
    if (call.method.equals("launch")) {
      launchResult = result;
      tellLaunchVideo();
      return;
    }
    if (call.method.equals("stop")) {
      for (PooledPlayer player : players) player.stop();
      result.success(null);
      return;
    }
    if (call.method.equals("wakeSound")) {
      audioOutput.keepAwake();
      result.success(null);
      return;
    }
    if (call.method.equals("dispose")) {
      releasePlayers();
      result.success(null);
      return;
    }
    Number index = call.argument("player");
    PooledPlayer player =
        index != null && index.intValue() >= 0 && index.intValue() < players.size()
            ? players.get(index.intValue())
            : null;
    if (player == null) {
      result.error("no_player", "No pooled player " + index, null);
      return;
    }
    switch (call.method) {
      case "prepare":
        Map<String, Object> load = call.arguments();
        if (player.id == 0 && launchSetup != null) {
          // Taken over without a create call, which else brings the app's current buffer options.
          Map<String, Object> setup = new HashMap<>(launchSetup);
          setup.put("buffer", load.get("buffer"));
          saveSetup(setup);
        }
        if (player.id == 0 && generation(load) == loadedWithCreate) {
          loadedWithCreate = -1;
        } else if (player.id == 0 && isLaunchVideo(load)) {
          setVolume(player, load);
          // Dart holds the player from here on, so it takes what it missed.
          launchVideoGeneration = generation(load);
          for (Map<String, Object> event : launchEvents) onPlayerEvent(event);
          forgetLaunchVideo();
        } else {
          if (player.id == 0) forgetLaunchVideo();
          prepare(player, load);
        }
        result.success(null);
        return;
      case "play":
        focusedPlayer = player.id;
        player.play();
        if (player.isPlayingWithSound()) audioOutput.keepAwake();
        result.success(null);
        return;
      case "focus":
        player.focus(Boolean.TRUE.equals(call.argument("plays")));
        result.success(null);
        return;
      case "pause":
        if (player.isPlayingWithSound()) audioOutput.keepAwake();
        player.pause();
        result.success(null);
        return;
      case "park":
        if (focusedPlayer == player.id) focusedPlayer = -1;
        if (player.isPlayingWithSound()) audioOutput.keepAwake();
        player.park();
        result.success(null);
        return;
      case "seekTo":
        player.seekTo(((Number) call.argument("positionMs")).longValue());
        result.success(null);
        return;
      case "setVolume":
        double volume = ((Number) call.argument("volume")).doubleValue();
        // A video loaded with its sound is about to play, or plays.
        if (volume > 0) audioOutput.keepAwake();
        player.setVolume(volume);
        result.success(null);
        return;
      case "setLooping":
        player.setLooping(Boolean.TRUE.equals(call.argument("looping")));
        result.success(null);
        return;
      case "position":
        long[] position = player.position();
        List<Long> reply = new ArrayList<>(2);
        reply.add(position[0]);
        reply.add(position[1]);
        result.success(reply);
        return;
      default:
        result.notImplemented();
    }
  }

  /**
   * Creates the players once and returns their texture ids, in pool order. The first player loads
   * the video that comes with the call, if any: sent on its own after this call's reply, a launch's
   * first video waited 550-620 ms behind the launch's Dart work on the main thread (Xiaomi 13 Lite).
   */
  private List<Long> create(MethodCall call) {
    Map<String, Object> arguments = call.arguments();
    Map<String, Object> firstLoad = call.argument("prepare");
    if (launchResult != null) {
      // No launch video, or none yet: Dart's own video is the first.
      launchResult.success(null);
      launchResult = null;
    }
    boolean isLaunchVideo = false;
    if (firstLoad != null) {
      Map<String, Object> setup = setupOf(arguments, firstLoad);
      saveSetup(setup);
      if (launchSetup != null && !isSamePool(setup, launchSetup)) {
        // The app's settings changed since the last launch.
        releasePlayers();
      } else {
        isLaunchVideo = isLaunchVideo(firstLoad);
      }
    }
    loadedWithCreate = firstLoad == null || isLaunchVideo ? -1 : generation(firstLoad);
    if (!isLaunchVideo) {
      forgetLaunchVideo();
      // The launch loaded another video, or Dart's pool was made again (a hot restart).
      if (!players.isEmpty() && firstLoad != null) prepare(players.get(0), firstLoad);
    }
    boolean isFirstToLoad = players.isEmpty() && firstLoad != null;
    addPlayers(arguments, isFirstToLoad ? firstLoad : null);
    return textureIds();
  }

  /** The players {@code create} asks for that are not there yet; the first loads {@code first}. */
  private void addPlayers(
      @NonNull Map<String, Object> create, @Nullable Map<String, Object> first) {
    Options options = options(create);
    int count = ((Number) create.get("count")).intValue();
    for (int id = players.size(); id < count; id++) {
      players.add(newPlayer(id, options));
      // It loads while the other players are created.
      if (id == 0 && first != null) prepare(players.get(0), first);
    }
  }

  @NonNull
  private List<Long> textureIds() {
    List<Long> ids = new ArrayList<>(players.size());
    for (PooledPlayer player : players) ids.add(player.textureId());
    return ids;
  }

  /** Whether the first player holds the video of {@code load} since the launch, and loaded it. */
  private boolean isLaunchVideo(@NonNull Map<String, Object> load) {
    return launchUrl != null && launchUrl.equals(load.get("url")) && !hasLaunchVideoFailed();
  }

  private void forgetLaunchVideo() {
    launchUrl = null;
    launchSetup = null;
    launchEvents.clear();
  }

  @NonNull
  private static Map<String, Object> launchVideoStopped() {
    Map<String, Object> event = new HashMap<>();
    event.put("player", 0);
    event.put("generation", LAUNCH_GENERATION);
    event.put("type", "error");
    event.put("message", "stopped in the background");
    return event;
  }

  private boolean hasLaunchVideoFailed() {
    for (Map<String, Object> event : launchEvents) {
      if ("error".equals(event.get("type"))) return true;
    }
    return false;
  }

  /**
   * Creates the first player as the app starts and loads {@code url} with it, muted and paused:
   * the video the app saved for its first screen ({@link LaunchPreload}), which Dart asks for only
   * once that screen is built. {@code setup} is the last launch's create call ({@link #readSetup}).
   * Dart takes the video over when it prepares the same one for the same players.
   */
  void loadAtLaunch(@NonNull String url, @NonNull Map<String, Object> setup) {
    // Dart was faster, or nobody is watching: in the background it held a decoder and the network.
    if (!players.isEmpty() || wasLeft) return;
    try {
      Map<String, Object> load = new HashMap<>(setup);
      load.put("url", url);
      load.put("generation", LAUNCH_GENERATION);
      load.put("volume", 0);
      players.add(newPlayer(0, options(setup)));
      prepare(players.get(0), load);
      launchUrl = url;
      launchSetup = setup;
      savedSetup = setup;
      tellLaunchVideo();
    } catch (RuntimeException e) {
      // Best effort: another app version may have saved the setup. Dart's create call follows.
      Log.e(TAG, "launch video not loaded", e);
      releasePlayers();
    }
  }

  /**
   * Answers Dart's "launch" call once there is a launch video: with it, its setup, every player's
   * texture and what the first player told so far. Its later events follow, so Home's first build
   * finds the video with its frame. Asked for only once that build ran, it came after a "create"
   * and a "prepare" round trip on the busy main thread, ~270 ms later (Xiaomi 13 Lite).
   */
  private void tellLaunchVideo() {
    if (launchResult == null || launchUrl == null) return;
    addPlayers(launchSetup, null);
    Map<String, Object> launch = new HashMap<>();
    launch.put("url", launchUrl);
    launch.put("setup", launchSetup);
    launch.put("textures", textureIds());
    launch.put("events", launchEvents);
    launchResult.success(launch);
    launchResult = null;
    isLaunchVideoTold = true;
  }

  @NonNull
  private PooledPlayer newPlayer(int id, @NonNull Options options) {
    return new PooledPlayer(
        id,
        context,
        VideoSurfaceProducers.create(textures),
        options,
        audioOutput,
        this::onPlayerEvent);
  }

  /**
   * The user looks at videos to open: the player the next one gets makes its decoders. Dart takes
   * the first player that is free. Not while a video loads or plays: a player making its decoders
   * delays another's start.
   */
  void warmUpNextPlayer() {
    for (PooledPlayer player : players) {
      if (player.isBusy()) return;
    }
    for (PooledPlayer player : players) {
      if (player.isFree()) {
        player.warmUp();
        return;
      }
    }
  }

  @VisibleForTesting
  boolean isSoundPlaying() {
    for (PooledPlayer player : players) {
      if (player.isSoundPlaying()) return true;
    }
    return false;
  }

  @SuppressWarnings("unchecked")
  @NonNull
  private static Options options(@NonNull Map<String, Object> create) {
    Options options = new Options();
    options.maxCacheBytes = asLong(create.get("maxCacheBytes"));
    options.maxFileBytes = asLong(create.get("maxFileBytes"));
    options.cacheDirectory = (String) create.get("cacheDirectory");
    options.enableCache = Boolean.TRUE.equals(create.get("enableCache"));
    Map<String, String> headers = (Map<String, String>) create.get("httpHeaders");
    if (headers != null) options.httpHeaders = headers;
    options.bufferOptions = bufferOptions((Map<String, Object>) create.get("buffer"));
    return options;
  }

  /** A create call without what names its first video: the part that stays from launch to launch. */
  @NonNull
  private static Map<String, Object> setupOf(
      @NonNull Map<String, Object> create, @NonNull Map<String, Object> firstLoad) {
    Map<String, Object> setup = new HashMap<>(create);
    setup.remove("prepare");
    setup.put("mixWithOthers", firstLoad.get("mixWithOthers"));
    return setup;
  }

  /**
   * Whether the two setups ask for the same players. Their buffer options may differ: they follow
   * the segment length of the first video each was made with.
   */
  private static boolean isSamePool(
      @NonNull Map<String, Object> setup, @NonNull Map<String, Object> other) {
    Map<String, Object> withOtherBuffer = new HashMap<>(setup);
    withOtherBuffer.put("buffer", other.get("buffer"));
    return withOtherBuffer.equals(other);
  }

  /** The setup of the last launch's create call, or null. Reads a file. */
  @SuppressWarnings("unchecked")
  @Nullable
  static Map<String, Object> readSetup(@NonNull Context context) {
    try {
      byte[] saved = setupFile(context).readFully();
      return (Map<String, Object>)
          StandardMessageCodec.INSTANCE.decodeMessage(ByteBuffer.wrap(saved));
    } catch (IOException | RuntimeException e) {
      // None yet, or damaged.
      return null;
    }
  }

  /** Keeps {@code setup} for the next launch, unless it is there already. */
  private void saveSetup(@NonNull Map<String, Object> setup) {
    if (setup.equals(savedSetup)) return;
    savedSetup = setup;
    new Thread(() -> writeSetup(context, setup), TAG).start();
  }

  private static void writeSetup(@NonNull Context context, @NonNull Map<String, Object> setup) {
    AtomicFile file = setupFile(context);
    ByteBuffer message = StandardMessageCodec.INSTANCE.encodeMessage(setup);
    message.flip();
    byte[] bytes = new byte[message.remaining()];
    message.get(bytes);
    FileOutputStream out = null;
    try {
      out = file.startWrite();
      out.write(bytes);
      file.finishWrite(out);
    } catch (IOException e) {
      Log.w(TAG, "setup not saved", e);
      file.failWrite(out);
    }
  }

  @NonNull
  private static AtomicFile setupFile(@NonNull Context context) {
    return new AtomicFile(new File(context.getFilesDir(), SETUP_FILE_NAME));
  }

  private void onPlayerEvent(@NonNull Map<String, Object> event) {
    if (generation(event) == LAUNCH_GENERATION) {
      if (launchVideoGeneration < 0) {
        launchEvents.add(event);
        if (isLaunchVideoTold) channel.invokeMethod("event", event);
        return;
      }
      event.put("generation", launchVideoGeneration);
    }
    channel.invokeMethod("event", event);
    // Back from the background, the video on screen moves: the ones beside it load again.
    if ("moving".equals(event.get("type"))) {
      for (PooledPlayer player : players) player.prepareStoppedInBackground();
    }
  }

  @SuppressWarnings("unchecked")
  private void prepare(@NonNull PooledPlayer player, @NonNull Map<String, Object> load) {
    String url = (String) load.get("url");
    player.prepare(
        url,
        generation(load),
        bufferOptions((Map<String, Object>) load.get("buffer")),
        Boolean.TRUE.equals(load.get("mixWithOthers")),
        takePreload.apply(url));
    setVolume(player, load);
  }

  /** With the load: a muted video whose volume came later decoded its sound meanwhile. */
  private static void setVolume(@NonNull PooledPlayer player, @NonNull Map<String, Object> load) {
    Number volume = (Number) load.get("volume");
    if (volume != null) player.setVolume(volume.doubleValue());
  }

  private static long generation(@NonNull Map<String, Object> message) {
    return ((Number) message.get("generation")).longValue();
  }

  @NonNull
  private static VideoPlayerBufferOptions bufferOptions(@Nullable Map<String, Object> m) {
    if (m == null) {
      throw new IllegalArgumentException("buffer options missing");
    }
    return new VideoPlayerBufferOptions(
        asLong(m.get("minBufferMs")),
        asLong(m.get("maxBufferMs")),
        asLong(m.get("bufferForPlaybackMs")),
        asLong(m.get("bufferForPlaybackAfterRebufferMs")),
        asLong(m.get("minDurationForQualityIncreaseMs")),
        asLong(m.get("maxDurationForQualityDecreaseMs")),
        asLong(m.get("minDurationToRetainAfterDiscardMs")),
        asLong(m.get("maxWidthToDiscard")).intValue(),
        asLong(m.get("maxHeightToDiscard")).intValue(),
        ((Number) m.get("bandwidthFraction")).doubleValue(),
        ((Number) m.get("bufferedFractionToLiveEdgeForQualityIncrease")).doubleValue(),
        m.get("playingMinBufferMs") == null ? null : asLong(m.get("playingMinBufferMs")),
        m.get("playingMaxBufferMs") == null ? null : asLong(m.get("playingMaxBufferMs")));
  }

  private static Long asLong(Object value) {
    return ((Number) value).longValue();
  }

  /**
   * Gives the hardware decoders back while the app is in the background, as every player is paused
   * there, except the focused player's: stopped, it started again on a new decoder at the return
   * and its video moved 610-640 ms after play (Galaxy S26, Xiaomi 13 Lite), against at once when
   * kept paused at its frame. The others load again once a video moves ({@link #onPlayerEvent}).
   */
  @Override
  public void onTrimMemory(int level) {
    // Off the screen, nothing is about to play.
    if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
      audioOutput.stop();
      wasLeft = true;
    }
    if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
      // Stopped before Dart has it, the launch video loads anew with Dart's call.
      if (launchUrl != null) onPlayerEvent(launchVideoStopped());
      for (PooledPlayer player : players) {
        if (player.id != focusedPlayer || !player.hasFirstFrame()) player.stopInBackground();
      }
    }
  }

  @Override
  public void onConfigurationChanged(@NonNull Configuration newConfig) {}

  /** Required by {@link android.content.ComponentCallbacks}; {@link #onTrimMemory} replaces it. */
  @Deprecated
  @Override
  public void onLowMemory() {}

}
