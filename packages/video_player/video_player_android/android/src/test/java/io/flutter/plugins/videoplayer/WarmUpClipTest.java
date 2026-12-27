// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.os.Looper;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.test.utils.FakeRenderer;
import androidx.test.core.app.ApplicationProvider;
import java.time.Duration;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
@UnstableApi
public final class WarmUpClipTest {
  // The decoders made for it take the feed's videos: H.264 of 720p and AAC at 48 kHz. A sample size
  // named by the clip would size them for its few bytes.
  @Test
  public void theClipIsLikeAVideoOfTheFeed() throws InterruptedException {
    Context context = ApplicationProvider.getApplicationContext();
    ExoPlayer player =
        new ExoPlayer.Builder(
                context,
                (handler, video, audio, text, metadata) ->
                    new Renderer[] {
                      new FakeRenderer(C.TRACK_TYPE_VIDEO), new FakeRenderer(C.TRACK_TYPE_AUDIO)
                    })
            .build();
    player.setMediaSource(PooledPlayer.warmUpClip(context));
    player.prepare();
    for (int i = 0; i < 2000 && player.getPlaybackState() != Player.STATE_READY; i++) {
      Thread.sleep(5);
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5));
    }

    assertEquals(Player.STATE_READY, player.getPlaybackState());
    Format video = player.getCurrentTracks().getGroups().get(0).getTrackFormat(0);
    assertEquals(MimeTypes.VIDEO_H264, video.sampleMimeType);
    assertEquals(720, video.width);
    assertEquals(1280, video.height);
    assertEquals(Format.NO_VALUE, video.maxInputSize);
    Format audio = player.getCurrentTracks().getGroups().get(1).getTrackFormat(0);
    assertEquals(MimeTypes.AUDIO_AAC, audio.sampleMimeType);
    assertEquals(48_000, audio.sampleRate);
    assertEquals(2, audio.channelCount);
    player.release();
  }
}
