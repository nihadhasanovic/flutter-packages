// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.res.Configuration;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.util.UnstableApi;
import io.flutter.plugin.common.BinaryMessenger;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel;
import io.flutter.view.TextureRegistry;
import java.util.ArrayList;
import java.util.Collections;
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
  private final AudioOutputWarmer audioOutput = new AudioOutputWarmer();

  /** The player last asked to play and not parked since, or -1: kept through a memory trim. */
  private int focusedPlayer = -1;

  /**
   * The generation the first player loaded with the pool's creation, until Dart's own prepare of
   * it arrives (skipped), or -1.
   */
  private long loadedWithCreate = -1;

  FeedPlayerPool(
      @NonNull Context context,
      @NonNull BinaryMessenger messenger,
      @NonNull TextureRegistry textures,
      @NonNull Function<String, Runnable> takePreload) {
    this.context = context;
    this.textures = textures;
    this.takePreload = takePreload;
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
  }

  @Override
  public void onMethodCall(@NonNull MethodCall call, @NonNull MethodChannel.Result result) {
    if (call.method.equals("create")) {
      result.success(create(call));
      return;
    }
    if (call.method.equals("stop")) {
      for (PooledPlayer player : players) player.stop();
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
        if (player.id == 0 && generation(load) == loadedWithCreate) {
          loadedWithCreate = -1;
        } else {
          prepare(player, load);
        }
        result.success(null);
        return;
      case "play":
        focusedPlayer = player.id;
        player.play();
        result.success(null);
        return;
      case "focus":
        player.focus();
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
    Map<String, Object> firstLoad = call.argument("prepare");
    loadedWithCreate = firstLoad == null ? -1 : generation(firstLoad);
    if (players.isEmpty()) {
      Options options = new Options();
      options.maxCacheBytes = ((Number) call.argument("maxCacheBytes")).longValue();
      options.maxFileBytes = ((Number) call.argument("maxFileBytes")).longValue();
      options.cacheDirectory = call.argument("cacheDirectory");
      options.enableCache = Boolean.TRUE.equals(call.argument("enableCache"));
      Map<String, String> headers = call.argument("httpHeaders");
      if (headers != null) options.httpHeaders = headers;
      options.bufferOptions = bufferOptions(call.argument("buffer"));
      int count = ((Number) call.argument("count")).intValue();
      for (int id = 0; id < count; id++) {
        players.add(
            new PooledPlayer(
                id,
                context,
                textures.createSurfaceProducer(),
                options,
                event -> channel.invokeMethod("event", event)));
        // It loads while the other players are created.
        if (id == 0 && firstLoad != null) prepare(players.get(0), firstLoad);
      }
    } else if (firstLoad != null) {
      // Dart's pool made again (a hot restart).
      prepare(players.get(0), firstLoad);
    }
    List<Long> ids = new ArrayList<>(players.size());
    for (PooledPlayer player : players) ids.add(player.textureId());
    return ids;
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

  private static long generation(@NonNull Map<String, Object> load) {
    return ((Number) load.get("generation")).longValue();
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
   * kept paused at its frame.
   */
  @Override
  public void onTrimMemory(int level) {
    // Off the screen, nothing is about to play.
    if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) audioOutput.stop();
    if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
      for (PooledPlayer player : players) {
        if (player.id != focusedPlayer || !player.hasFirstFrame()) player.stop();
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
