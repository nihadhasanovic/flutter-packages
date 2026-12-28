// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Choreographer;
import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.annotation.VisibleForTesting;
import androidx.media3.common.C;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.Flags;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.Clock;
import androidx.media3.common.util.ExperimentalApi;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DecoderReuseEvaluation;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.audio.AudioRendererEventListener;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.metadata.MetadataOutput;
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer;
import androidx.media3.exoplayer.video.VideoRendererEventListener;
import java.util.ArrayList;
import java.util.function.BooleanSupplier;

/**
 * Media3's renderers, built for the feed:
 *
 * <ul>
 *   <li>From Android 13, video decoders hand frames to Flutter's texture paced ({@link
 *       PacedVideoFrames}).
 *   <li>No metadata renderers: the HLS streams' ID3 track, which the app never reads, kept a
 *       metadata renderer started, and a started renderer wakes the playback loop every 10 ms.
 *       With the video renderer saying when its next frame is due, watching a reel took 14% less
 *       CPU (Media3 1.12, Xiaomi 13 Lite).
 *   <li>A video decoder is kept between SDR videos whose colour signalling differs, and is sized
 *       for any 720p video, upright or not: Media3 otherwise makes a new decoder for the next video
 *       (50 to 77 ms each).
 *   <li>Sound starts sooner ({@link FeedAudioTracks}), and muted sound is not decoded ({@link
 *       SilentStartAudioRenderer}).
 * </ul>
 */
@OptIn(markerClass = {UnstableApi.class, ExperimentalApi.class})
final class FeedRenderersFactory extends DefaultRenderersFactory {
  /** Decoders are sized at least this on each side, so the next video of the feed fits them. */
  private static final int MIN_DECODER_SIDE = 1280;

  static {
    // Process-wide in Media3: the video renderer reports when its next frame is due, so the
    // playback loop runs when there is work instead of every 10 ms.
    Flags.enableFlag(Flags.FLAG_VIDEO_RENDERER_DURATION_TO_PROGRESS);
  }

  @VisibleForTesting final BooleanSupplier givesUpOnHungDecoder;

  private final FeedAudioTracks audioTracks;

  /** See {@link SilentStartAudioRenderer}. Playback thread. */
  private long shownFrameUs = C.TIME_UNSET;

  /**
   * Main thread: the pacing samples the main thread's choreographer. While {@code
   * givesUpOnHungDecoder}, asked on the playback thread, a player whose decoder hangs fails with a
   * {@link PacedVideoFrames.HungDecoderException} (from Android 13).
   */
  FeedRenderersFactory(
      @NonNull Context context,
      @NonNull BooleanSupplier givesUpOnHungDecoder,
      @NonNull FeedAudioTracks audioTracks) {
    super(context);
    this.givesUpOnHungDecoder = givesUpOnHungDecoder;
    this.audioTracks = audioTracks;
  }

  @NonNull
  @Override
  protected MediaCodecAdapter.Factory getCodecAdapterFactory() {
    MediaCodecAdapter.Factory codecs = super.getCodecAdapterFactory();
    if (Build.VERSION.SDK_INT < 33) {
      return codecs;
    }
    Choreographer choreographer = Choreographer.getInstance();
    return configuration -> {
      MediaCodecAdapter codec = codecs.createAdapter(configuration);
      return MimeTypes.isVideo(configuration.format.sampleMimeType)
          ? new PacedVideoFrames.PacedCodecAdapter(
              codec, choreographer, Clock.DEFAULT, givesUpOnHungDecoder)
          : codec;
    };
  }

  @Override
  protected void buildMetadataRenderers(
      @NonNull Context context,
      @NonNull MetadataOutput output,
      @NonNull Looper outputLooper,
      int extensionRendererMode,
      @NonNull ArrayList<Renderer> out) {}

  @SuppressWarnings("deprecation") // See FeedAudioTracks.
  @NonNull
  @Override
  protected AudioSink buildAudioSink(
      @NonNull Context context,
      boolean enableFloatOutput,
      boolean enableAudioOutputPlaybackParams) {
    return new DefaultAudioSink.Builder(context)
        .setEnableFloatOutput(enableFloatOutput)
        .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
        .setAudioTrackProvider(audioTracks)
        .build();
  }

  @Override
  protected void buildAudioRenderers(
      @NonNull Context context,
      int extensionRendererMode,
      @NonNull MediaCodecSelector mediaCodecSelector,
      boolean enableDecoderFallback,
      @NonNull AudioSink audioSink,
      @NonNull Handler eventHandler,
      @NonNull AudioRendererEventListener eventListener,
      @NonNull ArrayList<Renderer> out) {
    // The renderer DefaultRenderersFactory builds; the plugin has no extension renderers.
    out.add(
        new SilentStartAudioRenderer(
            context,
            getCodecAdapterFactory(),
            mediaCodecSelector,
            enableDecoderFallback,
            eventHandler,
            eventListener,
            audioSink,
            audioTracks::isOutputAwake,
            () -> shownFrameUs));
  }

  @Override
  protected void buildVideoRenderers(
      @NonNull Context context,
      int extensionRendererMode,
      @NonNull MediaCodecSelector mediaCodecSelector,
      boolean enableDecoderFallback,
      @NonNull Handler eventHandler,
      @NonNull VideoRendererEventListener eventListener,
      long allowedVideoJoiningTimeMs,
      @NonNull ArrayList<Renderer> out) {
    // The renderer DefaultRenderersFactory builds; the plugin has no extension renderers.
    MediaCodecVideoRenderer.Builder builder =
        new MediaCodecVideoRenderer.Builder(context)
            .setCodecAdapterFactory(getCodecAdapterFactory())
            .setMediaCodecSelector(mediaCodecSelector)
            .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
            .setEnableDecoderFallback(enableDecoderFallback)
            .setEventHandler(eventHandler)
            .setEventListener(eventListener)
            .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY);
    out.add(new ReusingVideoRenderer(builder));
  }

  /** Media3's video renderer, keeping its decoder for more of the feed's videos. */
  private final class ReusingVideoRenderer extends MediaCodecVideoRenderer {
    ReusingVideoRenderer(MediaCodecVideoRenderer.Builder builder) {
      super(builder);
    }

    @Override
    protected void onPositionReset(
        long positionUs, boolean joining, boolean sampleStreamIsResetToKeyFrame)
        throws ExoPlaybackException {
      shownFrameUs = C.TIME_UNSET;
      super.onPositionReset(positionUs, joining, sampleStreamIsResetToKeyFrame);
    }

    @Override
    protected void renderOutputBufferV21(
        @NonNull MediaCodecAdapter codec, int index, long presentationTimeUs, long releaseTimeNs) {
      super.renderOutputBufferV21(codec, index, presentationTimeUs, releaseTimeNs);
      shownFrameUs = presentationTimeUs + getOutputStreamOffsetUs();
    }

    /**
     * Room for any 720p video, upright or not. Media3 sizes a decoder for the video it is made
     * for, so a 720x960 video's decoder could not take the next 720x1280 one.
     */
    @NonNull
    @Override
    protected CodecMaxValues getCodecMaxValues(
        @NonNull MediaCodecInfo codecInfo, @NonNull Format format, @NonNull Format[] streamFormats) {
      CodecMaxValues values = super.getCodecMaxValues(codecInfo, format, streamFormats);
      int side = Math.max(MIN_DECODER_SIDE, Math.max(values.width, values.height));
      Format square = format.buildUpon().setWidth(side).setHeight(side).build();
      return new CodecMaxValues(
          side, side, Math.max(values.inputSize, getMaxInputSize(codecInfo, square)));
    }

    /**
     * Keeps the decoder when only the colour signalling changed between two SDR videos (a BT.601
     * matrix or full range against the BT.709 default): an H.264 decoder reads the colour from
     * the stream. HDR still gets a new decoder.
     */
    @NonNull
    @Override
    protected DecoderReuseEvaluation canReuseCodec(
        @NonNull MediaCodecInfo codecInfo,
        @NonNull Format oldFormat,
        @NonNull Format newFormat,
        boolean isAdaptiveFormatChange) {
      DecoderReuseEvaluation evaluation =
          super.canReuseCodec(codecInfo, oldFormat, newFormat, isAdaptiveFormatChange);
      boolean onlyColourChanged =
          evaluation.discardReasons == DecoderReuseEvaluation.DISCARD_REASON_VIDEO_COLOR_INFO_CHANGED;
      if (!onlyColourChanged
          || ColorInfo.isTransferHdr(oldFormat.colorInfo)
          || ColorInfo.isTransferHdr(newFormat.colorInfo)) {
        return evaluation;
      }
      return new DecoderReuseEvaluation(
          codecInfo.name,
          oldFormat,
          newFormat,
          oldFormat.initializationDataEquals(newFormat)
              ? DecoderReuseEvaluation.REUSE_RESULT_YES_WITHOUT_RECONFIGURATION
              : DecoderReuseEvaluation.REUSE_RESULT_YES_WITH_RECONFIGURATION,
          /* discardReasons= */ 0);
    }
  }
}
