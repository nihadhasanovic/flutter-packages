// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.content.Context;
import android.os.Handler;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.Format;
import androidx.media3.common.util.Clock;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.FormatHolder;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.StandaloneMediaClock;
import androidx.media3.exoplayer.audio.AudioRendererEventListener;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer;
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.source.SampleStream;
import java.nio.ByteBuffer;

/**
 * Media3's audio renderer, except that a video that starts muted keeps time by the system clock,
 * as it would without an audio track.
 *
 * <p>Timed by its sound, a start waits for the audio output to begin: 40 to 60 ms more on the
 * Xiaomi 13 Lite, for sound nobody hears. While muted, the decoded sound is dropped as its time
 * comes instead of being written to an audio output, and an output that already holds sound starts
 * after the video's first frame. A video unmuted while it plays keeps the system clock until it
 * stops, its sound late by the output's latency until then. Muted means a volume of zero, which the
 * player sends here.
 *
 * <p>Sound nobody hears is not decoded at all: watching muted, the AAC decoder and its callbacks
 * took 40% of the app's CPU (379 to 225 ms/s on the Xiaomi).
 */
@OptIn(markerClass = UnstableApi.class)
final class SilentStartAudioRenderer extends MediaCodecAudioRenderer {
  private final AudioSink audioSink;
  private final StandaloneMediaClock systemClock = new StandaloneMediaClock(Clock.DEFAULT);
  private final FormatHolder skipFormatHolder = new FormatHolder();
  private final DecoderInputBuffer skipBuffer = DecoderInputBuffer.newNoDataInstance();
  private boolean isSilent;
  private boolean keepsSystemTime;

  /** Started muted, the audio output has yet to start. */
  private boolean isOutputStartPending;

  SilentStartAudioRenderer(
      @NonNull Context context,
      @NonNull MediaCodecAdapter.Factory codecAdapterFactory,
      @NonNull MediaCodecSelector mediaCodecSelector,
      boolean enableDecoderFallback,
      @Nullable Handler eventHandler,
      @Nullable AudioRendererEventListener eventListener,
      @NonNull AudioSink audioSink) {
    super(
        context,
        codecAdapterFactory,
        mediaCodecSelector,
        enableDecoderFallback,
        eventHandler,
        eventListener,
        audioSink);
    this.audioSink = audioSink;
  }

  @Override
  public void handleMessage(int messageType, @Nullable Object message)
      throws ExoPlaybackException {
    if (messageType == Renderer.MSG_SET_VOLUME) {
      isSilent = message instanceof Float && (Float) message == 0f;
    }
    super.handleMessage(messageType, message);
  }

  @Override
  protected void onPositionReset(
      long positionUs, boolean joining, boolean sampleStreamIsResetToKeyFrame)
      throws ExoPlaybackException {
    super.onPositionReset(positionUs, joining, sampleStreamIsResetToKeyFrame);
    systemClock.resetPosition(positionUs);
  }

  @Override
  protected void onStarted() {
    // From where the sound stopped, unless the system clock kept the time before.
    if (isSilent && !keepsSystemTime) systemClock.resetPosition(super.getPositionUs());
    keepsSystemTime = isSilent;
    if (keepsSystemTime) {
      systemClock.start();
      // The video renderer renders before this one in each pass.
      isOutputStartPending = true;
    } else {
      super.onStarted();
    }
  }

  @Override
  public void render(long positionUs, long elapsedRealtimeUs) throws ExoPlaybackException {
    if (isOutputStartPending) {
      isOutputStartPending = false;
      super.onStarted();
    }
    if (dropsSound()) {
      skipSound(positionUs);
      return;
    }
    super.render(positionUs, elapsedRealtimeUs);
  }

  /**
   * Reads the stream up to the position without decoding, as Media3 does for a track without a
   * decoder, and to its end, so the next loop follows. The decoder is let go and made again once
   * the sound is on; the renderer then asks for the format, which the stream always gives it.
   */
  private void skipSound(long positionUs) {
    if (getCodec() != null) releaseCodec();
    skipSource(positionUs);
    skipBuffer.clear();
    readSource(
        skipFormatHolder,
        skipBuffer,
        SampleStream.FLAG_OMIT_SAMPLE_DATA | SampleStream.FLAG_PEEK);
    if (skipBuffer.isEndOfStream()) {
      skipBuffer.clear();
      readSource(skipFormatHolder, skipBuffer, SampleStream.FLAG_OMIT_SAMPLE_DATA);
    }
  }

  @Override
  protected void onStopped() {
    isOutputStartPending = false;
    systemClock.stop();
    super.onStopped();
  }

  @Override
  public long getPositionUs() {
    return keepsSystemTime ? systemClock.getPositionUs() : super.getPositionUs();
  }

  /**
   * Timed by its sound, a playing video needs it written, heard or not; sound already written goes
   * on.
   */
  private boolean dropsSound() {
    return isSilent
        && (keepsSystemTime || getState() != STATE_STARTED)
        && !audioSink.hasPendingData();
  }

  // Media3's renderer is ready only with sound written. Unheard, the sound holds nothing up, as
  // without an audio track.
  @Override
  public boolean isReady() {
    return dropsSound() || super.isReady();
  }

  // Media3's renderer ends with the last sound its decoder returns. Unheard, there is none: it ends
  // with the stream, or a muted video that does not loop never ended (a story stayed on its last
  // frame).
  @Override
  public boolean isEnded() {
    return dropsSound() ? hasReadStreamToEnd() : super.isEnded();
  }

  // With its sound dropped, the renderer has nothing to do, playing or not. Media3 would otherwise
  // wake the playback loop every 10 ms for it.
  @Override
  protected long getDurationToProgressUs(
      long positionUs, long elapsedRealtimeUs, boolean isOnBufferAvailableListenerRegistered) {
    return dropsSound()
        ? Renderer.DEFAULT_IDLE_DURATION_TO_PROGRESS_US
        : super.getDurationToProgressUs(
            positionUs, elapsedRealtimeUs, isOnBufferAvailableListenerRegistered);
  }

  @Override
  protected boolean processOutputBuffer(
      long positionUs,
      long elapsedRealtimeUs,
      @Nullable MediaCodecAdapter codec,
      @Nullable ByteBuffer buffer,
      int bufferIndex,
      int bufferFlags,
      int sampleCount,
      long bufferPresentationTimeUs,
      boolean isDecodeOnlyBuffer,
      boolean isLastBuffer,
      @NonNull Format format)
      throws ExoPlaybackException {
    if (!dropsSound()) {
      return super.processOutputBuffer(
          positionUs,
          elapsedRealtimeUs,
          codec,
          buffer,
          bufferIndex,
          bufferFlags,
          sampleCount,
          bufferPresentationTimeUs,
          isDecodeOnlyBuffer,
          isLastBuffer,
          format);
    }
    if (bufferPresentationTimeUs > positionUs && !isDecodeOnlyBuffer) return false;
    if (codec != null) codec.releaseOutputBuffer(bufferIndex, false);
    decoderCounters.skippedOutputBufferCount += sampleCount;
    // The sound written next, once unmuted, starts the output's timeline afresh.
    audioSink.handleDiscontinuity();
    return true;
  }
}
