// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import java.time.Duration;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class AudioOutputWarmerTest {
  private final AudioOutputWarmer warmer = new AudioOutputWarmer();

  @After
  public void tearDown() {
    warmer.dispose();
  }

  private void advance(long ms) {
    Looper looper = warmer.looper();
    if (looper != null) shadowOf(looper).idleFor(Duration.ofMillis(ms));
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
  public void stopEndsTheSilenceAtOnce() {
    warmer.keepAwake();
    advance(0);
    warmer.stop();
    advance(0);
    assertFalse(warmer.isPlayingSilence());
  }

  @Test
  @Config(sdk = 25)
  public void doesNothingBeforeAndroid8() {
    warmer.keepAwake();
    assertNull(warmer.looper());
    assertFalse(warmer.isPlayingSilence());
  }
}
