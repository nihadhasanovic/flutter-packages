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
import androidx.media3.common.C;
import androidx.media3.common.util.Clock;
import androidx.media3.common.util.ThrowingRunnable;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.decoder.CryptoInfo;
import androidx.media3.exoplayer.RenderersFactory;
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.List;
import java.util.function.BooleanSupplier;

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
   * The feed's renderers ({@link FeedRenderersFactory}); from Android 13, with video decoders that
   * hand frames over paced. Call on the main thread.
   */
  static RenderersFactory renderersFactory(Context context) {
    return new FeedRenderersFactory(
        context, /* givesUpOnHungDecoder= */ () -> false, new FeedAudioTracks());
  }

  /** The decoder hangs: it needs a new one, on a new surface, as it still holds the old one. */
  static final class HungDecoderException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    HungDecoderException() {
      super("The video decoder takes data and gives no frames");
    }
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

    /**
     * A decoder that has no room for more of a video's data and gave no frame for this long since
     * the last it took hangs. Samsung's Exynos decoder does after some flushes (3 to 7 of 800 videos
     * flung through on a Galaxy S26): it takes six frames and is silent for 8 to 70 s, and flushes
     * meanwhile can wait for it, so its player showed no video. A first frame otherwise comes 23 ms
     * after the data, 111 ms at most (1,665 videos).
     */
    private static final long HUNG_MS = 500;

    private final MediaCodecAdapter codec;
    private final Choreographer choreographer;
    private final Clock clock;

    /** Whether to throw {@link HungDecoderException} instead of waiting for a decoder that hangs. */
    private final BooleanSupplier givesUpOnHungDecoder;

    /** When the decoder last took data, since its last flush. */
    private long lastInputAtMs = C.TIME_UNSET;

    /** It gave a frame since its last flush. */
    private boolean hasGivenFrame;

    /** The decoder had no room for more data when last asked. */
    private boolean isFull;

    private boolean isHung;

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

    PacedCodecAdapter(
        MediaCodecAdapter codec,
        Choreographer choreographer,
        Clock clock,
        BooleanSupplier givesUpOnHungDecoder) {
      this.codec = codec;
      this.choreographer = choreographer;
      this.clock = clock;
      this.givesUpOnHungDecoder = givesUpOnHungDecoder;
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
      // Its flush would wait until it recovers.
      isHung |= isSilent();
      if (isHung) return;
      codec.flush();
      lastInputAtMs = C.TIME_UNSET;
      hasGivenFrame = false;
    }

    private boolean isSilent() {
      return isFull
          && !hasGivenFrame
          && lastInputAtMs != C.TIME_UNSET
          && clock.elapsedRealtime() - lastInputAtMs > HUNG_MS
          && givesUpOnHungDecoder.getAsBoolean();
    }

    @Override
    public void release() {
      dropPending();
      codec.release();
    }

    @Override
    public int dequeueInputBufferIndex() {
      int index = codec.dequeueInputBufferIndex();
      isFull = index == MediaCodec.INFO_TRY_AGAIN_LATER;
      return index;
    }

    @Override
    public int dequeueOutputBufferIndex(@NonNull MediaCodec.BufferInfo bufferInfo) {
      if (isHung) throw new HungDecoderException();
      int index = codec.dequeueOutputBufferIndex(bufferInfo);
      if (index >= 0) hasGivenFrame = true;
      if (index == MediaCodec.INFO_TRY_AGAIN_LATER && isSilent()) {
        isHung = true;
        throw new HungDecoderException();
      }
      return index;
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
    public <E extends Exception> void useBuffer(@NonNull ThrowingRunnable<E> runnable) throws E {
      codec.useBuffer(runnable);
    }

    @Override
    public void maybeThrowError() {
      codec.maybeThrowError();
    }

    @Nullable
    @Override
    public ByteBuffer getOutputBuffer(int index) {
      return codec.getOutputBuffer(index);
    }

    @Override
    public void queueInputBuffer(int index, int offset, int size, long presentationTimeUs, int flags) {
      lastInputAtMs = clock.elapsedRealtime();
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
