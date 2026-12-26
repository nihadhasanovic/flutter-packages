package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.media.MediaCodec;
import android.view.Choreographer;
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter;
import androidx.media3.test.utils.FakeClock;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class PacedVideoFramesTest {
  private static final long MS = 1_000_000L;
  private static final long FRAME_LATENCY_NS = 24 * MS;

  private final FakeClock clock = new FakeClock(/* initialTimeMs= */ 0);
  private MediaCodecAdapter codec;
  private Choreographer choreographer;
  private PacedVideoFrames.PacedCodecAdapter adapter;
  private final ArgumentCaptor<Choreographer.VsyncCallback> vsyncCallback =
      ArgumentCaptor.forClass(Choreographer.VsyncCallback.class);

  @Before
  public void setUp() {
    codec = mock(MediaCodecAdapter.class);
    choreographer = mock(Choreographer.class);
    adapter =
        new PacedVideoFrames.PacedCodecAdapter(
            codec, choreographer, clock, /* givesUpOnHungDecoder= */ () -> true);
  }

  /** Runs the frame-latency sample the adapter asked for, as the main thread's next vsync would. */
  private void deliverVsync(long frameLatencyNs) {
    verify(choreographer).postVsyncCallback(vsyncCallback.capture());
    Choreographer.FrameTimeline timeline = mock(Choreographer.FrameTimeline.class);
    when(timeline.getExpectedPresentationTimeNanos()).thenReturn(1_000 * MS + frameLatencyNs);
    Choreographer.FrameData frameData = mock(Choreographer.FrameData.class);
    when(frameData.getFrameTimeNanos()).thenReturn(1_000 * MS);
    when(frameData.getPreferredFrameTimeline()).thenReturn(timeline);
    vsyncCallback.getValue().onVsync(frameData);
  }

  private void advance(long ms) {
    clock.advanceTime(ms);
    ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS);
  }

  @Test
  public void handsFramesOverAtOnceUntilTheFrameLatencyIsKnown() {
    long releaseTimeNs = clock.nanoTime() + 40 * MS;

    adapter.releaseOutputBuffer(1, releaseTimeNs);

    verify(codec).releaseOutputBuffer(1, releaseTimeNs);
  }

  @Test
  public void holdsAFrameUntilOneFrameLatencyBeforeItsReleaseTime() {
    deliverVsync(FRAME_LATENCY_NS);
    long releaseTimeNs = clock.nanoTime() + 40 * MS;

    adapter.releaseOutputBuffer(1, releaseTimeNs);
    advance(15);
    verify(codec, never()).releaseOutputBuffer(anyInt(), anyLong());

    advance(1);
    verify(codec).releaseOutputBuffer(1, releaseTimeNs);
  }

  @Test
  public void handsFramesOverInOrder() {
    deliverVsync(FRAME_LATENCY_NS);
    long now = clock.nanoTime();

    adapter.releaseOutputBuffer(1, now + 40 * MS);
    adapter.releaseOutputBuffer(2, now + 73 * MS);
    advance(50);

    InOrder order = inOrder(codec);
    order.verify(codec).releaseOutputBuffer(1, now + 40 * MS);
    order.verify(codec).releaseOutputBuffer(2, now + 73 * MS);
  }

  @Test
  public void aFrameShownNowGoesOutAfterTheHeldFrames() {
    deliverVsync(FRAME_LATENCY_NS);
    long releaseTimeNs = clock.nanoTime() + 40 * MS;

    adapter.releaseOutputBuffer(1, releaseTimeNs);
    adapter.releaseOutputBuffer(2, true);

    InOrder order = inOrder(codec);
    order.verify(codec).releaseOutputBuffer(1, releaseTimeNs);
    order.verify(codec).releaseOutputBuffer(2, true);
  }

  @Test
  public void flushDropsHeldFrames() {
    deliverVsync(FRAME_LATENCY_NS);

    adapter.releaseOutputBuffer(1, clock.nanoTime() + 40 * MS);
    adapter.flush();
    advance(100);

    verify(codec).flush();
    verify(codec, never()).releaseOutputBuffer(anyInt(), anyLong());
  }

  @Test
  public void releaseDropsHeldFrames() {
    deliverVsync(FRAME_LATENCY_NS);

    adapter.releaseOutputBuffer(1, clock.nanoTime() + 40 * MS);
    adapter.release();
    advance(100);

    verify(codec).release();
    verify(codec, never()).releaseOutputBuffer(anyInt(), anyLong());
  }

  @Test
  public void samplesTheFrameLatencyAgainAfterHalfASecond() {
    deliverVsync(FRAME_LATENCY_NS);

    adapter.releaseOutputBuffer(1, clock.nanoTime());
    verify(choreographer, times(1)).postVsyncCallback(vsyncCallback.getValue());

    advance(501);
    adapter.releaseOutputBuffer(2, clock.nanoTime());
    verify(choreographer, times(2)).postVsyncCallback(vsyncCallback.getValue());
  }

  /** The renderer asks for frames, then gives the decoder {@code count}: more than it has room for. */
  private void fill(int count) {
    when(codec.dequeueOutputBufferIndex(any())).thenReturn(MediaCodec.INFO_TRY_AGAIN_LATER);
    for (int i = 0; i < count; i++) {
      give(i);
    }
    when(codec.dequeueInputBufferIndex()).thenReturn(MediaCodec.INFO_TRY_AGAIN_LATER);
    adapter.dequeueInputBufferIndex();
  }

  private void give(int frame) {
    when(codec.dequeueInputBufferIndex()).thenReturn(frame);
    adapter.queueInputBuffer(adapter.dequeueInputBufferIndex(), 0, 1000, frame * 33_000L, 0);
  }

  private int nextFrame() {
    return adapter.dequeueOutputBufferIndex(new MediaCodec.BufferInfo());
  }

  @Test
  public void aDecoderThatHangsIsGivenUp() {
    fill(6);
    advance(500);
    assertEquals(MediaCodec.INFO_TRY_AGAIN_LATER, nextFrame());
    advance(1);
    assertThrows(PacedVideoFrames.HungDecoderException.class, this::nextFrame);

    // Its flush could wait for it, up to a minute. Its release doesn't.
    adapter.flush();
    verify(codec, never()).flush();
    adapter.release();
    verify(codec).release();
  }

  @Test
  public void aHungDecoderIsGivenUpByTheNextVideo() {
    fill(6);
    advance(501);

    adapter.flush();

    verify(codec, never()).flush();
    assertThrows(PacedVideoFrames.HungDecoderException.class, this::nextFrame);
  }

  // On a slow network, the frames it needs for its first one are still to come.
  @Test
  public void aDecoderWithRoomForMoreDataIsWaitedFor() {
    fill(6);
    when(codec.dequeueInputBufferIndex()).thenReturn(6);
    adapter.dequeueInputBufferIndex();
    advance(5_000);

    assertEquals(MediaCodec.INFO_TRY_AGAIN_LATER, nextFrame());
    adapter.flush();
    verify(codec).flush();
  }

  // The rest of its first frame's data comes late, all at once.
  @Test
  public void aDecoderThatJustTookDataIsWaitedFor() {
    fill(2);
    advance(5_000);
    fill(4);
    assertEquals(MediaCodec.INFO_TRY_AGAIN_LATER, nextFrame());
    advance(500);
    assertEquals(MediaCodec.INFO_TRY_AGAIN_LATER, nextFrame());
    advance(1);
    assertThrows(PacedVideoFrames.HungDecoderException.class, this::nextFrame);
  }

  // Paused on its first frame, a video ahead fills its decoder and leaves it so.
  @Test
  public void aFullDecoderThatGaveAFrameIsWaitedFor() {
    fill(6);
    when(codec.dequeueOutputBufferIndex(any())).thenReturn(3, MediaCodec.INFO_TRY_AGAIN_LATER);
    assertEquals(3, nextFrame());
    advance(5_000);
    assertEquals(MediaCodec.INFO_TRY_AGAIN_LATER, nextFrame());

    // The next video's data starts the wait anew.
    adapter.flush();
    advance(5_000);
    fill(6);
    assertEquals(MediaCodec.INFO_TRY_AGAIN_LATER, nextFrame());
    advance(501);
    assertThrows(PacedVideoFrames.HungDecoderException.class, this::nextFrame);
  }

  // As a per-video player does, and a video that got its new decoder.
  @Test
  public void aHungDecoderIsWaitedForIfNotToBeGivenUp() {
    adapter =
        new PacedVideoFrames.PacedCodecAdapter(
            codec, choreographer, clock, /* givesUpOnHungDecoder= */ () -> false);
    fill(6);
    advance(5_000);

    assertEquals(MediaCodec.INFO_TRY_AGAIN_LATER, nextFrame());
  }
}
