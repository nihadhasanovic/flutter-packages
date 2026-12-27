// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.content.Context;
import android.media.AudioTrack;
import android.os.Build;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.annotation.VisibleForTesting;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioTrackProvider;

/**
 * Media3's audio tracks, made for a quick start: while a video has sound, its frames wait for its
 * audio to be heard.
 *
 * <ul>
 *   <li>They play on Android's low-latency output, not the deep-buffer one they get by default: a
 *       reel swipe with sound took 150 to 230 ms from play to the first moving frame against 80 to
 *       115 ms with this (Xiaomi 13 Lite).
 *   <li>From Android 12 they are heard once {@link #START_MS} of sound are written. By default
 *       that takes a full buffer, 0.5 s of sound in Media3, which a video that plays as soon as it
 *       is loaded had yet to decode.
 * </ul>
 */
@OptIn(markerClass = UnstableApi.class)
@SuppressWarnings("deprecation") // Its successor can't be given a track made on another thread.
class FeedAudioTracks implements DefaultAudioSink.AudioTrackProvider {
  /** The sound written before a track is heard, once it was asked to play. */
  @VisibleForTesting static final int START_MS = 100;

  private final DefaultAudioTrackProvider tracks =
      new DefaultAudioTrackProvider() {
        @NonNull
        @Override
        protected AudioTrack.Builder customizeAudioTrackBuilder(@NonNull AudioTrack.Builder track) {
          return Build.VERSION.SDK_INT >= 26
              ? track.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
              : track;
        }
      };

  /** Whether the output plays already, so that a track is heard as it starts. Any thread. */
  boolean isOutputAwake() {
    return false;
  }

  /** Any thread. */
  @NonNull
  @Override
  public AudioTrack getAudioTrack(
      @NonNull AudioSink.AudioTrackConfig config,
      @NonNull AudioAttributes attributes,
      int sessionId,
      @Nullable Context context) {
    AudioTrack track = tracks.getAudioTrack(config, attributes, sessionId, context);
    if (Build.VERSION.SDK_INT >= 31
        && track.getState() == AudioTrack.STATE_INITIALIZED
        && Util.isEncodingLinearPcm(config.encoding)) {
      track.setStartThresholdInFrames(config.sampleRate * START_MS / 1000);
    }
    return track;
  }
}
