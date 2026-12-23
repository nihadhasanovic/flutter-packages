// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static androidx.media3.test.utils.FakeSampleStream.FakeSampleStreamItem.END_OF_STREAM_ITEM;
import static androidx.media3.test.utils.FakeSampleStream.FakeSampleStreamItem.oneByteSample;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.content.Context;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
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

  @Test
  public void aMutedVideosSoundEndsWithItsStream() throws Exception {
    Context context = ApplicationProvider.getApplicationContext();
    AudioSink audioSink = mock(AudioSink.class);
    when(audioSink.supportsFormat(AAC)).thenReturn(true);
    SilentStartAudioRenderer renderer =
        new SilentStartAudioRenderer(
            context,
            MediaCodecAdapter.Factory.getDefault(context),
            MediaCodecSelector.DEFAULT,
            /* enableDecoderFallback= */ false,
            /* eventHandler= */ null,
            /* eventListener= */ null,
            audioSink);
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
    renderer.handleMessage(Renderer.MSG_SET_VOLUME, 0f);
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

    renderer.render(/* positionUs= */ 0, /* elapsedRealtimeUs= */ 0);
    assertFalse(renderer.isEnded());

    renderer.render(/* positionUs= */ 2_000_000, /* elapsedRealtimeUs= */ 2_000_000);
    assertTrue(renderer.isEnded());
  }
}
