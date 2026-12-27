// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import android.media.AudioFormat;
import android.media.AudioTrack;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.exoplayer.audio.AudioSink;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Answers;
import org.mockito.MockedConstruction;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class FeedAudioTracksTest {
  /** The track made for 0.5 s of 48 kHz stereo. */
  private static AudioTrack make() {
    AudioTrack track = mock(AudioTrack.class);
    when(track.getState()).thenReturn(AudioTrack.STATE_INITIALIZED);
    try (MockedConstruction<AudioTrack.Builder> builders =
        mockConstruction(
            AudioTrack.Builder.class,
            withSettings().defaultAnswer(Answers.RETURNS_SELF),
            (builder, context) -> when(builder.build()).thenReturn(track))) {
      AudioSink.AudioTrackConfig config =
          new AudioSink.AudioTrackConfig(
              C.ENCODING_PCM_16BIT,
              48_000,
              AudioFormat.CHANNEL_OUT_STEREO,
              /* tunneling= */ false,
              /* offload= */ false,
              /* bufferSize= */ 96_000);
      new FeedAudioTracks()
          .getAudioTrack(config, AudioAttributes.DEFAULT, /* sessionId= */ 1, /* context= */ null);
      assertEquals(1, builders.constructed().size());
      verify(builders.constructed().get(0))
          .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
    }
    return track;
  }

  // A video played as soon as it was loaded waited for 0.5 s of sound to be decoded.
  @Test
  public void aTrackIsHeardBeforeItsBufferIsFull() {
    verify(make()).setStartThresholdInFrames(4_800);
  }

  @Test
  @Config(sdk = 30)
  public void beforeAndroid12ATrackIsMadeWithoutIt() {
    // Android 11 has no such method: a call would fail here.
    make();
  }
}
