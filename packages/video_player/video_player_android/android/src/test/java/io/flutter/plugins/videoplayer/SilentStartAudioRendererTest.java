// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static androidx.media3.test.utils.FakeSampleStream.FakeSampleStreamItem.END_OF_STREAM_ITEM;
import static androidx.media3.test.utils.FakeSampleStream.FakeSampleStreamItem.oneByteSample;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.os.SystemClock;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Timeline;
import androidx.media3.common.util.Clock;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.RendererConfiguration;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.drm.DrmSessionEventListener;
import androidx.media3.exoplayer.drm.DrmSessionManager;
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.upstream.DefaultAllocator;
import androidx.media3.test.utils.FakeSampleStream;
import androidx.test.core.app.ApplicationProvider;
import com.google.common.collect.ImmutableList;
import java.nio.ByteBuffer;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
@UnstableApi
public class SilentStartAudioRendererTest {
  private static final Format AAC =
      new Format.Builder()
          .setSampleMimeType(MimeTypes.AUDIO_AAC)
          .setChannelCount(2)
          .setSampleRate(44100)
          .build();

  private final AudioSink audioSink = mock(AudioSink.class);
  private boolean isOutputAwake = true;
  private long shownFrameUs = C.TIME_UNSET;

  @Before
  public void setUp() {
    SilentStartAudioRenderer.joinLeadUs = 60_000;
    SilentStartAudioRenderer.soundDelayUs = C.TIME_UNSET;
    when(audioSink.getPlaybackParameters()).thenReturn(PlaybackParameters.DEFAULT);
  }

  @Test
  public void aMutedVideosSoundEndsWithItsStream() throws Exception {
    SilentStartAudioRenderer renderer = startMuted();

    renderer.render(/* positionUs= */ 0, /* elapsedRealtimeUs= */ 0);
    assertFalse(renderer.isEnded());

    renderer.render(/* positionUs= */ 2_000_000, /* elapsedRealtimeUs= */ 2_000_000);
    assertTrue(renderer.isEnded());
  }

  @Test
  public void aMutedVideoStartsAtTheFrameOnTheScreen() throws Exception {
    shownFrameUs = 66_667;
    SilentStartAudioRenderer renderer = startMuted();
    assertEquals(66_667, renderer.getPositionUs());
    SystemClock.sleep(100);
    assertEquals(166_667, renderer.getPositionUs());

    // Started again where it stopped, not at a frame behind it.
    renderer.stop();
    shownFrameUs = 133_333;
    renderer.start();
    assertEquals(166_667, renderer.getPositionUs());

    // A frame of another loop.
    shownFrameUs = 9_000_000;
    assertEquals(0, startMuted().getPositionUs());
  }

  @Test
  public void aVideoUnmutedWhileItPlaysGoesOnUntilItsSoundIsHeard() throws Exception {
    SilentStartAudioRenderer renderer = startMuted();
    renderer.render(/* positionUs= */ 0, /* elapsedRealtimeUs= */ 0);
    SystemClock.sleep(100);

    renderer.handleMessage(Renderer.MSG_SET_VOLUME, 1f);

    // Not a sound decoded or written yet: the picture does not wait for it.
    assertTrue(renderer.isReady());
    SystemClock.sleep(20);
    assertEquals(120_000, renderer.getPositionUs());

    // Sound whose time is over before it could be heard is left out.
    assertTrue(write(renderer, /* timeUs= */ 170_000));
    verify(audioSink, never()).handleBuffer(any(), anyLong(), anyInt());
    write(renderer, /* timeUs= */ 190_000);
    verify(audioSink).handleBuffer(any(), eq(190_000L), anyInt());
    when(audioSink.hasPendingData()).thenReturn(true);
    write(renderer, /* timeUs= */ 170_001);
    verify(audioSink).handleBuffer(any(), eq(170_001L), anyInt());

    // Written, not heard: the system clock still keeps the time.
    when(audioSink.getCurrentPositionUs(anyBoolean())).thenReturn(190_000L);
    SystemClock.sleep(80);
    assertEquals(200_000, renderer.getPositionUs());

    // Heard a little late: the time waits for the sound, and never goes back.
    when(audioSink.getCurrentPositionUs(anyBoolean())).thenReturn(191_000L);
    assertEquals(200_000, renderer.getPositionUs());
    SystemClock.sleep(50);
    assertEquals(200_000, renderer.getPositionUs());
    when(audioSink.getCurrentPositionUs(anyBoolean())).thenReturn(241_000L);
    assertEquals(241_000, renderer.getPositionUs());
    // The next video's sound starts that much earlier.
    assertEquals(69_000, SilentStartAudioRenderer.joinLeadUs);
    // The sound keeps the time now, so the picture waits for it as Media3's does.
    when(audioSink.hasPendingData()).thenReturn(false);
    assertFalse(renderer.isReady());
  }

  @Test
  public void aVideoMutedAgainBeforeItsSoundIsHeardKeepsTheSystemClock() throws Exception {
    SilentStartAudioRenderer renderer = startMuted();
    renderer.render(/* positionUs= */ 0, /* elapsedRealtimeUs= */ 0);
    renderer.handleMessage(Renderer.MSG_SET_VOLUME, 1f);
    renderer.handleMessage(Renderer.MSG_SET_VOLUME, 0f);

    SystemClock.sleep(100);
    when(audioSink.getCurrentPositionUs(anyBoolean())).thenReturn(5_000_000L);

    assertEquals(100_000, renderer.getPositionUs());
    assertTrue(renderer.isReady());
  }

  @Test
  public void aVideoStoppedBeforeItsSoundIsHeardWaitsForItAtTheNextStart() throws Exception {
    SilentStartAudioRenderer renderer = startMuted();
    renderer.render(/* positionUs= */ 0, /* elapsedRealtimeUs= */ 0);
    renderer.handleMessage(Renderer.MSG_SET_VOLUME, 1f);

    renderer.stop();
    assertFalse(renderer.isReady());
    renderer.start();
    assertFalse(renderer.isReady());
  }

  @Test
  public void aVideoWithSoundRunsByTheSystemClockUntilItsSoundsTimeIsKnown() throws Exception {
    SilentStartAudioRenderer.soundDelayUs = 0;
    SilentStartAudioRenderer renderer = start(/* volume= */ 1f);

    SystemClock.sleep(60);
    assertEquals(60_000, renderer.getPositionUs());

    // The output's first word: the sound was on time.
    heard(62_000);
    assertEquals(62_000, renderer.getPositionUs());
    SystemClock.sleep(10);
    assertEquals(62_000, renderer.getPositionUs());
    assertEquals(-2_000, SilentStartAudioRenderer.soundDelayUs);
  }

  @Test
  public void aPictureAheadOfItsSoundWaitsForItWithoutStopping() throws Exception {
    SilentStartAudioRenderer.soundDelayUs = 0;
    SilentStartAudioRenderer renderer = start(/* volume= */ 1f);
    SystemClock.sleep(60);
    assertEquals(60_000, renderer.getPositionUs());

    heard(20_000);
    assertEquals(60_000, renderer.getPositionUs());
    heard(420_000);
    assertEquals(440_000, renderer.getPositionUs());

    // Stopped and started again: it does not go back, nor further ahead than it may.
    renderer.stop();
    assertEquals(440_000, renderer.getPositionUs());
    renderer.start();
    SystemClock.sleep(500);
    assertEquals(545_000, renderer.getPositionUs());

    heard(620_000);
    assertEquals(620_000, renderer.getPositionUs());
  }

  @Test
  public void aVideoStoppedAsItsSoundIsFirstHeardGoesOnFromWhereItStood() throws Exception {
    SilentStartAudioRenderer.soundDelayUs = 0;
    SilentStartAudioRenderer renderer = start(/* volume= */ 1f);
    SystemClock.sleep(60);
    assertEquals(60_000, renderer.getPositionUs());

    heard(20_000);
    renderer.stop();
    assertEquals(60_000, renderer.getPositionUs());
    // The output played what it still held.
    heard(30_000);
    renderer.start();
    assertEquals(60_000, renderer.getPositionUs());
  }

  @Test
  public void aVideoMutedAndUnmutedWithItsSoundWrittenIsTimedByItAgain() throws Exception {
    SilentStartAudioRenderer.soundDelayUs = 0;
    SilentStartAudioRenderer renderer = start(/* volume= */ 1f);
    when(audioSink.hasPendingData()).thenReturn(true);
    SystemClock.sleep(60);
    assertEquals(60_000, renderer.getPositionUs());
    heard(20_000);

    renderer.handleMessage(Renderer.MSG_SET_VOLUME, 0f);
    renderer.stop();
    renderer.start();
    SystemClock.sleep(100);
    heard(120_000);
    assertEquals(160_000, renderer.getPositionUs());

    renderer.handleMessage(Renderer.MSG_SET_VOLUME, 1f);
    assertEquals(160_000, renderer.getPositionUs());
    heard(520_000);
    assertEquals(540_000, renderer.getPositionUs());
  }

  @Test
  public void aVideoWhoseSoundWouldBeLateWaitsForIt() throws Exception {
    // Nobody knows yet how late.
    waitsForItsSound(start(/* volume= */ 1f));
    assertEquals(190_000, SilentStartAudioRenderer.soundDelayUs);
    // As late as the last one.
    waitsForItsSound(start(/* volume= */ 1f));
    // On an output that has yet to wake up.
    SilentStartAudioRenderer.soundDelayUs = 0;
    isOutputAwake = false;
    waitsForItsSound(start(/* volume= */ 1f));
    // That says nothing of an output that is awake.
    assertEquals(0, SilentStartAudioRenderer.soundDelayUs);
  }

  private void waitsForItsSound(SilentStartAudioRenderer renderer) {
    SystemClock.sleep(200);
    assertEquals(0, renderer.getPositionUs());
    heard(10_000);
    assertEquals(10_000, renderer.getPositionUs());
    heard(0);
  }

  private void heard(long positionUs) {
    when(audioSink.getCurrentPositionUs(anyBoolean())).thenReturn(positionUs);
  }

  private static boolean write(SilentStartAudioRenderer renderer, long timeUs) throws Exception {
    return renderer.processOutputBuffer(
        /* positionUs= */ 0,
        /* elapsedRealtimeUs= */ 0,
        /* codec= */ null,
        ByteBuffer.allocateDirect(4),
        /* bufferIndex= */ 0,
        /* bufferFlags= */ 0,
        /* sampleCount= */ 1,
        timeUs,
        /* isDecodeOnlyBuffer= */ false,
        /* isLastBuffer= */ false,
        AAC);
  }

  private SilentStartAudioRenderer startMuted() throws Exception {
    return start(/* volume= */ 0f);
  }

  private SilentStartAudioRenderer start(float volume) throws Exception {
    Context context = ApplicationProvider.getApplicationContext();
    when(audioSink.supportsFormat(AAC)).thenReturn(true);
    SilentStartAudioRenderer renderer =
        new SilentStartAudioRenderer(
            context,
            MediaCodecAdapter.Factory.getDefault(context),
            MediaCodecSelector.DEFAULT,
            /* enableDecoderFallback= */ false,
            /* eventHandler= */ null,
            /* eventListener= */ null,
            audioSink,
            () -> isOutputAwake,
            () -> shownFrameUs);
    FakeSampleStream sound =
        new FakeSampleStream(
            new DefaultAllocator(/* trimOnReset= */ true, /* individualAllocationSize= */ 1024),
            /* mediaSourceEventDispatcher= */ null,
            DrmSessionManager.DRM_UNSUPPORTED,
            new DrmSessionEventListener.EventDispatcher(),
            AAC,
            ImmutableList.of(
                oneByteSample(0, C.BUFFER_FLAG_KEY_FRAME),
                oneByteSample(1_000_000, C.BUFFER_FLAG_KEY_FRAME),
                END_OF_STREAM_ITEM));
    sound.writeData(/* startPositionUs= */ 0);

    renderer.init(/* index= */ 0, PlayerId.UNSET, Clock.DEFAULT);
    renderer.handleMessage(Renderer.MSG_SET_VOLUME, volume);
    renderer.enable(
        RendererConfiguration.DEFAULT,
        new Format[] {AAC},
        sound,
        /* positionUs= */ 0,
        /* joining= */ false,
        /* mayRenderStartOfStream= */ true,
        /* startPositionUs= */ 0,
        /* offsetUs= */ 0,
        new MediaSource.MediaPeriodId(new Object()));
    renderer.setTimeline(Timeline.EMPTY);
    renderer.setCurrentStreamFinal();
    renderer.start();
    return renderer;
  }
}
