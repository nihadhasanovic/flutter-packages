package io.flutter.plugins.videoplayer;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.view.Choreographer;
import android.view.Surface;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.annotation.RequiresApi;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.Clock;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.decoder.CryptoInfo;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.RenderersFactory;
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.List;

/**
 * Hands each video frame to Flutter's texture so that it reaches the screen on the refresh Media3
 * chose for it, in sync with the audio.
 *
 * <p>Media3 releases a decoded frame up to 50 ms before its release time, with that time attached,
 * for the system compositor to show it then. Flutter's texture ignores the time: the next Flutter
 * frame draws it, and that frame reaches the screen one app-frame latency later. Released frames
 * were shown 20 ms before their sound on average, and a 30 fps video's frames 3, 4 or 5 refreshes
 * apart instead of every 4.
 */
@OptIn(markerClass = UnstableApi.class)
final class PacedVideoFrames {
  private PacedVideoFrames() {}

  /** The latest app-frame latency any paced decoder sampled; 0 before the first sample. */
  private static volatile long lastFrameLatencyNs;

  /**
   * How long before its release time a paced frame reaches the surface: 0 when frames go out
   * unpaced, which hands them over at once, so a frame is on the surface by its release time
   * either way.
   */
  static long frameLatencyNs() {
    return lastFrameLatencyNs;
  }

  /**
   * Media3's default renderers; from Android 13, with video decoders that hand frames over paced.
   * Call on the main thread.
   */
  static RenderersFactory renderersFactory(Context context) {
    if (Build.VERSION.SDK_INT < 33) {
      return new DefaultRenderersFactory(context);
    }
    Choreographer choreographer = Choreographer.getInstance();
    return new DefaultRenderersFactory(context) {
      @Override
      protected MediaCodecAdapter.Factory getCodecAdapterFactory() {
        MediaCodecAdapter.Factory codecs = super.getCodecAdapterFactory();
        return configuration -> {
          MediaCodecAdapter codec = codecs.createAdapter(configuration);
          return MimeTypes.isVideo(configuration.format.sampleMimeType)
              ? new PacedCodecAdapter(codec, choreographer, Clock.DEFAULT)
              : codec;
        };
      }
    };
  }

  /**
   * Holds each frame released for rendering until one app-frame latency before its release time:
   * the time from a vsync to the expected presentation of a frame drawn from it, sampled from the
   * main thread's choreographer every half second while frames flow (as Media3 samples vsync).
   * Runs on the playback thread, which calls every method of an adapter; frames go out in order.
   */
  @RequiresApi(33)
  static final class PacedCodecAdapter implements MediaCodecAdapter {
    private static final long SAMPLE_PERIOD_NS = 500_000_000L;

    private final MediaCodecAdapter codec;
    private final Choreographer choreographer;
    private final Clock clock;

    /** Frames waiting for their time: the buffer index and the release time. */
    private final ArrayDeque<long[]> pending = new ArrayDeque<>();

    private final Runnable releaseDueFrames = this::releaseDueFrames;
    @Nullable private Handler handler;

    /**
     * 24 ms on a 120 Hz Xiaomi 13 Lite. Written on the main thread; 0 until the first sample, when
     * frames go out unpaced.
     */
    private volatile long frameLatencyNs;

    private long frameLatencySampledAtNs;
    private final Choreographer.VsyncCallback sampleFrameLatency =
        frameData ->
            lastFrameLatencyNs =
                frameLatencyNs =
                    frameData.getPreferredFrameTimeline().getExpectedPresentationTimeNanos()
                        - frameData.getFrameTimeNanos();

    PacedCodecAdapter(MediaCodecAdapter codec, Choreographer choreographer, Clock clock) {
      this.codec = codec;
      this.choreographer = choreographer;
      this.clock = clock;
      sampleFrameLatency();
    }

    private void sampleFrameLatency() {
      frameLatencySampledAtNs = clock.nanoTime();
      choreographer.postVsyncCallback(sampleFrameLatency);
    }

    @Override
    public void releaseOutputBuffer(int index, long renderTimeStampNs) {
      pending.addLast(new long[] {index, renderTimeStampNs});
      releaseDueFrames();
    }

    private void releaseDueFrames() {
      if (handler == null) {
        handler = new Handler(Looper.myLooper());
      }
      handler.removeCallbacks(releaseDueFrames);
      if (clock.nanoTime() - frameLatencySampledAtNs > SAMPLE_PERIOD_NS) {
        sampleFrameLatency();
      }
      long latencyNs = frameLatencyNs;
      while (!pending.isEmpty()) {
        long[] next = pending.peekFirst();
        long delayNs = latencyNs == 0 ? 0 : next[1] - latencyNs - clock.nanoTime();
        if (delayNs > 0) {
          handler.postDelayed(releaseDueFrames, Math.max(1, delayNs / 1_000_000));
          return;
        }
        pending.removeFirst();
        codec.releaseOutputBuffer((int) next[0], next[1]);
      }
    }

    /** Hands over every held frame now, in order. */
    private void releaseAllPending() {
      while (!pending.isEmpty()) {
        long[] next = pending.removeFirst();
        codec.releaseOutputBuffer((int) next[0], next[1]);
      }
      if (handler != null) {
        handler.removeCallbacks(releaseDueFrames);
      }
    }

    /** Forgets the held frames: flushing or releasing the codec takes their buffers back. */
    private void dropPending() {
      pending.clear();
      if (handler != null) {
        handler.removeCallbacks(releaseDueFrames);
      }
    }

    @Override
    public void releaseOutputBuffer(int index, boolean render) {
      if (render) {
        releaseAllPending();
      }
      codec.releaseOutputBuffer(index, render);
    }

    @Override
    public void flush() {
      dropPending();
      codec.flush();
    }

    @Override
    public void release() {
      dropPending();
      codec.release();
    }

    @Override
    public int dequeueInputBufferIndex() {
      return codec.dequeueInputBufferIndex();
    }

    @Override
    public int dequeueOutputBufferIndex(@NonNull MediaCodec.BufferInfo bufferInfo) {
      return codec.dequeueOutputBufferIndex(bufferInfo);
    }

    @NonNull
    @Override
    public MediaFormat getOutputFormat() {
      return codec.getOutputFormat();
    }

    @Nullable
    @Override
    public ByteBuffer getInputBuffer(int index) {
      return codec.getInputBuffer(index);
    }

    @Override
    public void useInputBuffer(@NonNull Runnable onInputBufferAvailable) {
      codec.useInputBuffer(onInputBufferAvailable);
    }

    @Nullable
    @Override
    public ByteBuffer getOutputBuffer(int index) {
      return codec.getOutputBuffer(index);
    }

    @Override
    public void queueInputBuffer(int index, int offset, int size, long presentationTimeUs, int flags) {
      codec.queueInputBuffer(index, offset, size, presentationTimeUs, flags);
    }

    @Override
    public void queueSecureInputBuffer(
        int index, int offset, @NonNull CryptoInfo info, long presentationTimeUs, int flags) {
      codec.queueSecureInputBuffer(index, offset, info, presentationTimeUs, flags);
    }

    @Override
    public void setOnFrameRenderedListener(@NonNull OnFrameRenderedListener listener, @NonNull Handler handler) {
      codec.setOnFrameRenderedListener(listener, handler);
    }

    @Override
    public boolean registerOnBufferAvailableListener(@NonNull OnBufferAvailableListener listener) {
      return codec.registerOnBufferAvailableListener(listener);
    }

    @Override
    public void setOutputSurface(@NonNull Surface surface) {
      codec.setOutputSurface(surface);
    }

    @RequiresApi(35)
    @Override
    public void detachOutputSurface() {
      codec.detachOutputSurface();
    }

    @Override
    public void setParameters(@NonNull Bundle params) {
      codec.setParameters(params);
    }

    @Override
    public void setVideoScalingMode(int scalingMode) {
      codec.setVideoScalingMode(scalingMode);
    }

    @Override
    public boolean needsReconfiguration() {
      return codec.needsReconfiguration();
    }

    @Override
    public PersistableBundle getMetrics() {
      return codec.getMetrics();
    }

    @Override
    public void subscribeToVendorParameters(@NonNull List<String> names) {
      codec.subscribeToVendorParameters(names);
    }

    @Override
    public void unsubscribeFromVendorParameters(@NonNull List<String> names) {
      codec.unsubscribeFromVendorParameters(names);
    }
  }
}
