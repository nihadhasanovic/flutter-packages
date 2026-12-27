// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import androidx.annotation.GuardedBy;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.exoplayer.audio.AudioSink;
import java.util.function.BooleanSupplier;

/**
 * The feed players' audio tracks, and what makes the next video's sound start sooner: a sound
 * output kept awake, and a track made ahead.
 *
 * <p>The output is kept awake while the feed is about to start a video with sound, by playing
 * silence on the low-latency output the feeds' sound goes to ({@link FeedAudioTracks}).
 *
 * <p>A video with sound moves only once its sound is heard, and an output that played nothing for
 * a few seconds takes longer to be heard: a reel loaded just before its play moved 70 to 129 ms
 * after the play while another video's sound was playing, and 185 to 214 ms after 2.6 s or more
 * without sound (Xiaomi 13 Lite). The output is kept awake from a video's load with sound, and
 * for {@link #KEEP_AWAKE_MS} after the last such load or the last sound stopped, so opening the
 * next video soon after finds it awake: a reel opened 5 s after the last sound then moved 85 to
 * 131 ms after its play against 169 to 219 ms, and the app's first sound 109 to 140 ms against
 * 217 to 420 ms. An output kept awake costs the audio server and the audio HAL a quarter of a small
 * core together, with sound or silence on it.
 *
 * <p>Every track, the silence's too, plays in one audio session ({@link #sessionId()}), and the
 * silence goes on while a video's sound plays: Android makes a session's sound effects anew with
 * its first track to start, which held the player up for 20 to 36 ms at each start (Xiaomi 13
 * Lite; 1 to 3 ms with the silence playing). Making the track itself took it another 17 to 47 ms,
 * so the next one is made ahead.
 */
@OptIn(markerClass = UnstableApi.class)
final class AudioOutputWarmer extends FeedAudioTracks {
  private static final String TAG = "AudioOutputWarmer";

  /** How long the output is kept awake after the last load with sound, or the last sound. */
  static final long KEEP_AWAKE_MS = 10_000;

  /** An output that was idle is awake by then: the app's first sound took 420 ms at the most. */
  static final long WAKE_UP_MS = 500;

  /** Silence played in a loop: 1024 stereo 16-bit frames. */
  private static final int SILENCE_BYTES = 4096;

  // Its own thread, made on first use: making and releasing an audio track are calls to the
  // audio server, kept off the main thread.
  @Nullable private Handler handler;

  private final Handler mainHandler = new Handler(Looper.getMainLooper());
  private final BooleanSupplier isSoundPlaying;

  private final Context context;

  /** The audio session of the feed's tracks, once there are players. Main thread writes it. */
  private volatile int sessionId = C.AUDIO_SESSION_ID_UNSET;

  /** Warmer thread. */
  @Nullable private volatile AudioTrack track;

  /** Warmer thread, set before {@link #track}. */
  private volatile long silentSinceMs;

  /** A track like the last one a player asked for, for the next one. */
  @GuardedBy("this")
  @Nullable
  private AudioTrack nextTrack;

  @GuardedBy("this")
  @Nullable
  private AudioSink.AudioTrackConfig config;

  @GuardedBy("this")
  @Nullable
  private androidx.media3.common.AudioAttributes attributes;

  private final Runnable start = this::startSilence;
  private final Runnable release = this::releaseSilence;
  private final Runnable makeNextTrack = this::makeNextTrack;
  private final Runnable releaseUnlessSoundPlays = this::releaseUnlessSoundPlays;

  /** Main thread; {@code isSoundPlaying} is asked there too: the silence goes on while it is. */
  AudioOutputWarmer(@NonNull Context context, @NonNull BooleanSupplier isSoundPlaying) {
    this.context = context;
    this.isSoundPlaying = isSoundPlaying;
  }

  /** The audio session for each player's sound. Main thread. */
  @MainThread
  int sessionId() {
    if (sessionId == C.AUDIO_SESSION_ID_UNSET) {
      // An error (-1) if the audio server is down: then every player keeps a session of its own.
      sessionId = Math.max(C.AUDIO_SESSION_ID_UNSET, Util.generateAudioSessionId(context));
    }
    return sessionId;
  }

  /**
   * Plays silence until {@link #KEEP_AWAKE_MS} after the last call and the last sound, and has a
   * track ready for the next video. Main thread.
   */
  @MainThread
  void keepAwake() {
    if (Build.VERSION.SDK_INT < 26) return;
    if (handler == null) {
      HandlerThread thread = new HandlerThread(TAG);
      thread.start();
      handler = new Handler(thread.getLooper());
    }
    handler.post(start);
    handler.post(makeNextTrack);
    mainHandler.removeCallbacks(releaseUnlessSoundPlays);
    mainHandler.postDelayed(releaseUnlessSoundPlays, KEEP_AWAKE_MS);
  }

  private void releaseUnlessSoundPlays() {
    if (isSoundPlaying.getAsBoolean()) {
      mainHandler.postDelayed(releaseUnlessSoundPlays, KEEP_AWAKE_MS);
    } else if (handler != null) {
      handler.post(release);
    }
  }

  /** Stops the silence now, as when the app leaves the screen. Main thread. */
  @MainThread
  void stop() {
    mainHandler.removeCallbacks(releaseUnlessSoundPlays);
    if (handler == null) return;
    handler.post(release);
    handler.post(this::releaseNextTrack);
  }

  /** Stops the silence and its thread. Main thread. */
  @MainThread
  void dispose() {
    if (handler == null) return;
    stop();
    handler.getLooper().quitSafely();
    handler = null;
  }

  @VisibleForTesting
  boolean isPlayingSilence() {
    return track != null;
  }

  @Override
  boolean isOutputAwake() {
    return track != null && SystemClock.elapsedRealtime() - silentSinceMs >= WAKE_UP_MS;
  }

  @VisibleForTesting
  @Nullable
  synchronized AudioTrack nextTrack() {
    return nextTrack;
  }

  @VisibleForTesting
  @Nullable
  Looper looper() {
    return handler == null ? null : handler.getLooper();
  }

  /** The track made ahead if it fits, else a new one. A player's playback thread. */
  @NonNull
  @Override
  public AudioTrack getAudioTrack(
      @NonNull AudioSink.AudioTrackConfig config,
      @NonNull androidx.media3.common.AudioAttributes attributes,
      int sessionId,
      @Nullable Context context) {
    if (context == null && sessionId == this.sessionId) {
      synchronized (this) {
        AudioTrack next = nextTrack;
        nextTrack = null;
        boolean fits = isLike(config, this.config) && attributes.equals(this.attributes);
        this.config = config;
        this.attributes = attributes;
        if (next != null && fits) return next;
        if (next != null) next.release();
      }
    }
    return super.getAudioTrack(config, attributes, sessionId, context);
  }

  private static boolean isLike(
      @NonNull AudioSink.AudioTrackConfig a, @Nullable AudioSink.AudioTrackConfig b) {
    return b != null
        && a.encoding == b.encoding
        && a.sampleRate == b.sampleRate
        && a.channelConfig == b.channelConfig
        && a.tunneling == b.tunneling
        && a.offload == b.offload
        && a.bufferSize == b.bufferSize;
  }

  /** Warmer thread. A player that asks meanwhile waits for it, as making its own took longer. */
  private synchronized void makeNextTrack() {
    if (nextTrack != null || config == null || attributes == null) return;
    try {
      AudioTrack next = super.getAudioTrack(config, attributes, sessionId, /* context= */ null);
      if (next.getState() == AudioTrack.STATE_INITIALIZED) {
        nextTrack = next;
      } else {
        next.release();
      }
    } catch (RuntimeException e) {
      // The next player makes its own.
      Log.w(TAG, "Could not make a track", e);
    }
  }

  private synchronized void releaseNextTrack() {
    if (nextTrack != null) nextTrack.release();
    nextTrack = null;
  }

  private void startSilence() {
    if (track != null || Build.VERSION.SDK_INT < 26) return;
    AudioTrack silence = null;
    try {
      silence = newSilence(sessionId);
      silence.write(new byte[SILENCE_BYTES], 0, SILENCE_BYTES);
      silence.setLoopPoints(0, SILENCE_BYTES / 4, -1);
      silence.play();
      silentSinceMs = SystemClock.elapsedRealtime();
      track = silence;
      if (Vpm.isEnabled()) Vpm.log("output awake");
    } catch (RuntimeException e) {
      // Not kept awake: the next video's sound starts the output as before.
      Log.w(TAG, "Could not play silence", e);
      if (silence != null) silence.release();
    }
  }

  private void releaseSilence() {
    AudioTrack silence = track;
    if (silence == null) return;
    track = null;
    silence.release();
    if (Vpm.isEnabled()) Vpm.log("output idle");
  }

  /**
   * The attributes and performance mode of Media3's tracks for the feeds, so the silence keeps the
   * same output awake; the output's own sample rate.
   */
  @RequiresApi(26)
  private static AudioTrack newSilence(int sessionId) {
    return new AudioTrack.Builder()
        .setAudioAttributes(
            new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build())
        .setAudioFormat(
            new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build())
        .setTransferMode(AudioTrack.MODE_STATIC)
        .setBufferSizeInBytes(SILENCE_BYTES)
        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        .setSessionId(sessionId)
        .build();
  }
}
