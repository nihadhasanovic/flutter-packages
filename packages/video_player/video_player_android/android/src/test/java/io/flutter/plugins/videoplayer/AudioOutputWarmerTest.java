// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Looper;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.test.core.app.ApplicationProvider;
import java.time.Duration;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class AudioOutputWarmerTest {
  private static final AudioSink.AudioTrackConfig CONFIG = config(48_000);

  private boolean isSoundPlaying;
  private final AudioOutputWarmer warmer =
      new AudioOutputWarmer(ApplicationProvider.getApplicationContext(), () -> isSoundPlaying);

  @After
  public void tearDown() {
    warmer.dispose();
  }

  private void advance(long ms) {
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms));
    Looper looper = warmer.looper();
    if (looper != null) shadowOf(looper).idle();
  }

  private static AudioSink.AudioTrackConfig config(int sampleRate) {
    return new AudioSink.AudioTrackConfig(
        C.ENCODING_PCM_16BIT,
        sampleRate,
        AudioFormat.CHANNEL_OUT_STEREO,
        /* tunneling= */ false,
        /* offload= */ false,
        /* bufferSize= */ 96_000);
  }

  /** The track a player gets. */
  private AudioTrack take(AudioSink.AudioTrackConfig config, int sessionId) {
    return warmer.getAudioTrack(config, AudioAttributes.DEFAULT, sessionId, /* context= */ null);
  }

  @Test
  public void playsSilenceUntilKeepAwakeMsAfterTheLastCall() {
    warmer.keepAwake();
    advance(0);
    assertTrue(warmer.isPlayingSilence());

    advance(AudioOutputWarmer.KEEP_AWAKE_MS - 1000);
    warmer.keepAwake();
    advance(AudioOutputWarmer.KEEP_AWAKE_MS - 1000);
    assertTrue(warmer.isPlayingSilence());

    advance(1000);
    assertFalse(warmer.isPlayingSilence());
  }

  @Test
  public void theOutputIsAwakeOnceTheSilencePlayedAWhile() {
    warmer.keepAwake();
    advance(0);
    assertFalse(warmer.isOutputAwake());
    advance(AudioOutputWarmer.WAKE_UP_MS);
    assertTrue(warmer.isOutputAwake());

    warmer.stop();
    advance(0);
    assertFalse(warmer.isOutputAwake());
  }

  // Ended while a video plays, the sound effects of their session were made again at its next start.
  @Test
  public void theSilenceGoesOnWhileAVideosSoundPlays() {
    isSoundPlaying = true;
    warmer.keepAwake();
    advance(3 * AudioOutputWarmer.KEEP_AWAKE_MS);
    assertTrue(warmer.isPlayingSilence());

    isSoundPlaying = false;
    advance(AudioOutputWarmer.KEEP_AWAKE_MS);
    assertFalse(warmer.isPlayingSilence());
  }

  @Test
  public void aPlayerGetsATrackMadeAheadLikeTheLastOne() {
    int session = warmer.sessionId();
    AudioTrack first = take(CONFIG, session);
    warmer.keepAwake();
    advance(0);
    AudioTrack ahead = warmer.nextTrack();
    assertNotNull(ahead);
    assertNotSame(first, ahead);

    assertSame(ahead, take(CONFIG, session));
    // Each track once.
    assertNull(warmer.nextTrack());
    assertNotSame(ahead, take(CONFIG, session));
  }

  @Test
  public void aTrackThatDoesNotFitIsNotGiven() {
    int session = warmer.sessionId();
    take(CONFIG, session);
    warmer.keepAwake();
    advance(0);
    AudioTrack ahead = warmer.nextTrack();
    AudioTrack other = take(config(44_100), session);
    assertNotSame(ahead, other);
    assertEquals(44_100, other.getSampleRate());
    assertEquals(AudioTrack.STATE_UNINITIALIZED, ahead.getState());
    // Made for the video after it.
    warmer.keepAwake();
    advance(0);
    assertEquals(44_100, warmer.nextTrack().getSampleRate());

    // A player with a session of its own, as when the audio server gave none.
    assertNotSame(warmer.nextTrack(), take(config(44_100), session + 1));
  }

  @Test
  public void stopEndsTheSilenceAtOnce() {
    take(CONFIG, warmer.sessionId());
    warmer.keepAwake();
    advance(0);
    warmer.stop();
    advance(0);
    assertFalse(warmer.isPlayingSilence());
    assertNull(warmer.nextTrack());
  }

  @Test
  @Config(sdk = 25)
  public void doesNothingBeforeAndroid8() {
    warmer.keepAwake();
    assertNull(warmer.looper());
    assertFalse(warmer.isPlayingSilence());
  }
}
