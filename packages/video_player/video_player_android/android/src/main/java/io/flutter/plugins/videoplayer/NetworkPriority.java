// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Set;

/**
 * Gives the video on screen first claim on the network, players second and data-only preloads
 * what is left.
 *
 * <ul>
 *   <li>While a playing player is loading and has less than {@link #STARVED_BUFFER_MS} buffered,
 *       {@link #isForegroundStarved()} is true: paused players stop loading ({@link
 *       RoleAwareLoadControl}), except one still loading toward its start, and the segment a left
 *       video or a video ahead that can start is downloading stops reading ({@link HeldLoadGate}).
 *   <li>Data-only preloads ({@link ExactHlsSegmentDownloader}) pause between reads while {@link
 *       #shouldPreloadsWait()}: a playing player is starved, or a player is still initializing
 *       (buffering before it was first ready). The video the user lands on is initializing too,
 *       and on a slow network two preloads otherwise take most of the bandwidth its first segment
 *       needs.
 *   <li>On a slow network the videos ahead do not share it with a video the user has just opened
 *       ({@link #shouldAheadVideoWait}, {@link HeldLoadGate}): that one loads alone until it has
 *       {@link #OPENED_BUFFER_MS}.
 *   <li>On a fast network ({@link #FAST_NETWORK_BPS}), while a paused player has not reached its
 *       first frame ({@link #isNeighbourNotReady}), the playing player stops loading once it has
 *       {@link #FAST_NETWORK_STARVED_BUFFER_MS} buffered ({@link #shouldPlayingYield}) and preloads
 *       wait: the next videos' first segments go before a second segment of the playing one.
 * </ul>
 *
 * <p>On a slow network the neighbours otherwise take a share of the bandwidth the current video
 * needs, and it stalls or never starts. On a fast one ({@link #FAST_NETWORK_BPS}) both rules
 * cost more than they save: feed videos come in 2 s segments, so a video just swiped to plays
 * with one segment, under {@link #STARVED_BUFFER_MS}, and in swipes about 0.35 s apart every
 * neighbour's first segment waited behind the playing video's second, which the swipe then left
 * unwatched (their first frames came after their page had settled). There a playing player is
 * starved only under {@link #FAST_NETWORK_STARVED_BUFFER_MS} and preloads don't wait for
 * initializing players.
 *
 * <p>Players are sampled on the main thread, where ExoPlayer may be read, every {@link
 * #SAMPLE_INTERVAL_MS} while any is registered. A load control alone cannot tell: it is not asked
 * while a segment is downloading, so its view would go stale exactly when it matters.
 */
final class NetworkPriority {
  /** A playing player with less than this buffered gets the network to itself. */
  static final long STARVED_BUFFER_MS = 3000;

  /** The shared bandwidth estimate from which the network counts as fast. */
  static final long FAST_NETWORK_BPS = 15_000_000;

  /** On a fast network, a playing player with less than this buffered gets the network. */
  static final long FAST_NETWORK_STARVED_BUFFER_MS = 1000;

  static final long SAMPLE_INTERVAL_MS = 150;

  /**
   * What a video ahead loads before it leaves the network to the others ({@link #isAheadShort}).
   * Able to play from half a second on, it still stood on landing where the phone's sound output
   * starts only once it was given about that much sound: the rest had to come first.
   */
  static final long AHEAD_BUFFER_MS = 700;

  /** What a video just opened loads before the ones ahead share a slow network with it. */
  static final long OPENED_BUFFER_MS = 1000;

  /** Longest a preload read waits in one go, so a stuck player cannot block preloads forever. */
  static final long MAX_PRELOAD_WAIT_MS = 20000;

  private static final Set<ExoPlayer> players =
      Collections.newSetFromMap(new IdentityHashMap<>());
  /**
   * A paused player the user is on, still loading toward its first frame (the app plays it once
   * ready): it counts as playing. Main thread.
   */
  @Nullable private static ExoPlayer focused;
  /**
   * Players whose video the user left ({@link HeldLoadGate#leave}): their download is closed, so
   * one left before it was ready stays buffering, and is no neighbour still loading. Main thread.
   */
  private static final Set<ExoPlayer> left = Collections.newSetFromMap(new IdentityHashMap<>());
  /** Players given their video while the user was on none ({@link #setPrepared}). Main thread. */
  private static final Set<ExoPlayer> opened = Collections.newSetFromMap(new IdentityHashMap<>());
  // Created on first use, so the class loads without a main looper (JVM unit tests).
  @Nullable private static Handler handler;
  private static final Runnable sample = NetworkPriority::sample;
  private static boolean isSampling;
  private static volatile boolean starved;
  /** The URL of the starved player's video, or null. */
  @Nullable private static volatile String starvedUrl;
  private static volatile boolean initializing;
  private static volatile boolean fastNetwork;
  private static volatile boolean neighbourNotReady;
  private static volatile boolean playing;
  /** While the videos ahead wait for the one opened on a slow network, the URL of that one. */
  @Nullable private static volatile String turnUrl;

  private NetworkPriority() {}

  @MainThread
  static void register(@NonNull ExoPlayer player) {
    players.add(player);
    if (!isSampling) {
      isSampling = true;
      if (handler == null) {
        handler = new Handler(Looper.getMainLooper());
      }
      handler.post(sample);
    }
  }

  @MainThread
  static void unregister(@NonNull ExoPlayer player) {
    players.remove(player);
    left.remove(player);
    opened.remove(player);
    if (focused == player) {
      focused = null;
    }
    if (players.isEmpty()) {
      starved = false;
      starvedUrl = null;
      initializing = false;
      neighbourNotReady = false;
      playing = false;
      turnUrl = null;
    }
  }

  /** Marks {@code player} as the one the user is on while it is not playing yet, or unmarks it. */
  @MainThread
  static void setFocused(@NonNull ExoPlayer player, boolean isFocused) {
    if (isFocused) {
      focused = player;
      playing = true;
    } else if (focused == player) {
      focused = null;
    }
  }

  /**
   * {@code player} was given a video. With the user on none, it is one they open: a tap on a grid's
   * tile, or a feed's first video. The others are ahead of the one they are on.
   */
  @MainThread
  static void setPrepared(@NonNull ExoPlayer player) {
    if (landed() == null) {
      opened.add(player);
    } else {
      opened.remove(player);
    }
  }

  /** Marks {@code player}'s video as left by the user, or unmarks it. */
  @MainThread
  static void setLeft(@NonNull ExoPlayer player, boolean isLeft) {
    if (isLeft) {
      left.add(player);
    } else {
      left.remove(player);
    }
  }

  @MainThread
  static boolean isLeft(@NonNull ExoPlayer player) {
    return left.contains(player);
  }

  /** Whether the network is a fast one ({@link #FAST_NETWORK_BPS}), as last looked at. Any thread. */
  static boolean isFastNetwork() {
    return fastNetwork;
  }

  /** Whether a video is playing or about to (a player set to play, or focused). Any thread. */
  static boolean isAnyPlaying() {
    return playing;
  }

  /** Whether the playing video needs all the bandwidth right now. Any thread. */
  static boolean isForegroundStarved() {
    return starved;
  }

  /** Whether data-only preloads should leave the network to the players. Any thread. */
  static boolean shouldPreloadsWait() {
    return starved || (fastNetwork ? neighbourNotReady : initializing);
  }

  /**
   * Whether a player whose video {@code url} is held ({@link HeldLoadGate}) should stop reading: the
   * playing video is short of buffer, and is another one. The same video in another
   * player waits for this one's segment, which the cache locks while it downloads. Any thread.
   */
  static boolean shouldHeldVideoWait(@NonNull String url) {
    return starved && !url.equals(starvedUrl);
  }

  /**
   * Whether a video ahead of the user, {@code url}, should not download now: the network is slow and
   * the video just opened has it to itself ({@link #updateTurn}). Any thread.
   */
  static boolean shouldAheadVideoWait(@NonNull String url) {
    String turn = turnUrl;
    return turn != null && !fastNetwork && !url.equals(turn);
  }

  /**
   * Looks whether the videos ahead wait for the one the user is on. They do for one just opened,
   * until it has its first second loaded: with three more first segments beside its own it moved
   * twice as late, and stalled after that. Not for one swiped to: there the next swipes, which come
   * soon, waited longer than it had gained. Each sample looks; called too as a video is landed on or
   * can play, so that the videos ahead stop or go on at once.
   */
  @MainThread
  static void updateTurn() {
    @Nullable ExoPlayer landed = landed();
    boolean isOpening =
        landed != null
            && opened.contains(landed)
            && landed.getCurrentPosition() < OPENED_BUFFER_MS
            && isShortOf(landed, OPENED_BUFFER_MS);
    @Nullable String url = isOpening ? urlOf(landed) : null;
    if (!Objects.equals(url, turnUrl)) {
      turnUrl = url;
      HeldLoadGate.wakeAll();
    }
  }

  /** The player the user is on, or null: of two set to play, as one hands over, the ready one. */
  @Nullable
  private static ExoPlayer landed() {
    @Nullable ExoPlayer landed = null;
    for (ExoPlayer player : players) {
      if ((player.getPlayWhenReady() || player == focused)
          && (landed == null || player.getPlaybackState() == Player.STATE_READY)) {
        landed = player;
      }
    }
    return landed;
  }

  /**
   * Whether the paused {@code player}, not left by the user, still loads what its video needs to
   * move at once on landing.
   */
  @MainThread
  static boolean isAheadShort(@NonNull ExoPlayer player) {
    return !left.contains(player) && isShortOf(player, AHEAD_BUFFER_MS);
  }

  /** Whether {@code player} cannot play yet, or still loads and has less than {@code bufferMs}. */
  private static boolean isShortOf(@NonNull ExoPlayer player, long bufferMs) {
    int playbackState = player.getPlaybackState();
    return playbackState == Player.STATE_BUFFERING
        || (playbackState == Player.STATE_READY
            && player.isLoading()
            && player.getTotalBufferedDuration() < bufferMs);
  }

  @Nullable
  private static String urlOf(@NonNull ExoPlayer player) {
    MediaItem item = player.getCurrentMediaItem();
    return item == null || item.localConfiguration == null
        ? null
        : item.localConfiguration.uri.toString();
  }

  /**
   * Whether the playing player, with {@code bufferedUs} buffered, should leave the network to a
   * paused player still loading toward its first frame. Any thread.
   */
  static boolean shouldPlayingYield(long bufferedUs) {
    return fastNetwork
        && neighbourNotReady
        && bufferedUs >= FAST_NETWORK_STARVED_BUFFER_MS * 1000;
  }

  /**
   * Blocks while {@link #shouldPreloadsWait()}, for at most {@link #MAX_PRELOAD_WAIT_MS}, or until
   * {@code canceled} says so. Returns the time waited.
   */
  static long awaitPlayers(@NonNull Canceled canceled) throws InterruptedException {
    if (!shouldPreloadsWait()) {
      return 0;
    }
    final long start = System.nanoTime();
    while (shouldPreloadsWait() && !canceled.isCanceled()) {
      if (elapsedMsSince(start) >= MAX_PRELOAD_WAIT_MS) {
        break;
      }
      canceled.pause(SAMPLE_INTERVAL_MS);
    }
    return elapsedMsSince(start);
  }

  private static long elapsedMsSince(long startNanos) {
    return (System.nanoTime() - startNanos) / 1_000_000L;
  }

  @VisibleForTesting
  static void setForegroundStarvedForTest(boolean value) {
    starved = value;
  }

  @VisibleForTesting
  static void setStarvedUrlForTest(@Nullable String url) {
    starvedUrl = url;
  }

  @VisibleForTesting
  static void setTurnUrlForTest(@Nullable String url) {
    turnUrl = url;
  }

  @VisibleForTesting
  static void setInitializingForTest(boolean value) {
    initializing = value;
  }

  @VisibleForTesting
  static void setFastNetworkForTest(boolean value) {
    fastNetwork = value;
  }

  @VisibleForTesting
  static void setNeighbourNotReadyForTest(boolean value) {
    neighbourNotReady = value;
  }

  interface Canceled {
    boolean isCanceled();

    /** Waits between two looks at the players; a waiter that can be woken returns early. */
    default void pause(long ms) throws InterruptedException {
      Thread.sleep(ms);
    }
  }

  @MainThread
  private static void sample() {
    boolean anyStarved = false;
    @Nullable String anyStarvedUrl = null;
    boolean anyInitializing = false;
    boolean anyNeighbourNotReady = false;
    boolean anyPlaying = false;
    final Context context = ApplicationContextHolder.get();
    final boolean fast =
        context != null
            && SharedBandwidthMeter.get(context).getBitrateEstimate()
                >= FAST_NETWORK_BPS;
    for (ExoPlayer player : players) {
      if (left.contains(player)) {
        continue;
      }
      final int state = player.getPlaybackState();
      if (!anyStarved
          && isStarved(
              player.getPlayWhenReady() || player == focused,
              player.isLoading(),
              state,
              player.getTotalBufferedDuration(),
              fast)) {
        anyStarved = true;
        anyStarvedUrl = urlOf(player);
      }
      if (!anyInitializing && isInitializing(state, player.isLoading(), player.getDuration())) {
        anyInitializing = true;
      }
      if (!anyNeighbourNotReady && isNeighbourNotReady(player.getPlayWhenReady(), state)) {
        anyNeighbourNotReady = true;
      }
      if (player.getPlayWhenReady() || player == focused) {
        anyPlaying = true;
      }
    }
    starvedUrl = anyStarvedUrl;
    starved = anyStarved;
    initializing = anyInitializing;
    neighbourNotReady = anyNeighbourNotReady;
    playing = anyPlaying;
    fastNetwork = fast;
    updateTurn();
    if (players.isEmpty()) {
      isSampling = false;
      return;
    }
    if (handler != null) {
      handler.postDelayed(sample, SAMPLE_INTERVAL_MS);
    }
  }

  /**
   * Whether a player is loading toward its first ready state. A paused player that was ready stays
   * {@code STATE_READY}, and its duration is known once it was prepared, so buffering with an
   * unknown duration means it is still initializing.
   */
  @VisibleForTesting
  static boolean isInitializing(int playbackState, boolean isLoading, long durationMs) {
    return playbackState == Player.STATE_BUFFERING
        && isLoading
        && durationMs == androidx.media3.common.C.TIME_UNSET;
  }

  /**
   * Whether a player is a paused one (a video prepared ahead or behind) that has not reached its
   * first frame: a paused player that was ready stays {@code STATE_READY}.
   */
  @VisibleForTesting
  static boolean isNeighbourNotReady(boolean playWhenReady, int playbackState) {
    return !playWhenReady && playbackState == Player.STATE_BUFFERING;
  }

  @VisibleForTesting
  static boolean isStarved(
      boolean playWhenReady,
      boolean isLoading,
      int playbackState,
      long bufferedMs,
      boolean fastNetwork) {
    // A stalled video resumes only at RoleAwareLoadControl.REBUFFER_RESUME_US, over the fast
    // network's threshold: between the two it was frozen while its neighbours loaded.
    return playWhenReady
        && isLoading
        && playbackState != Player.STATE_ENDED
        && playbackState != Player.STATE_IDLE
        && (playbackState == Player.STATE_BUFFERING
            || bufferedMs < (fastNetwork ? FAST_NETWORK_STARVED_BUFFER_MS : STARVED_BUFFER_MS));
  }
}
