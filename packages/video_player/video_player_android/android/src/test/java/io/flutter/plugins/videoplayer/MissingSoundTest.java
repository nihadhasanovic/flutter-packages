// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.os.Looper;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.test.utils.FakeRenderer;
import androidx.test.core.app.ApplicationProvider;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
@UnstableApi
public final class MissingSoundTest {
  private final List<PlaybackException> errors = new ArrayList<>();
  private final FakeRenderer picture = new FakeRenderer(C.TRACK_TYPE_VIDEO);
  private ExoPlayer player;

  @Before
  public void setUp() {
    Context context = ApplicationProvider.getApplicationContext();
    player =
        new ExoPlayer.Builder(
                context,
                (handler, video, audio, text, metadata) ->
                    new Renderer[] {picture, new FakeRenderer(C.TRACK_TYPE_AUDIO)})
            .build();
    player.setMediaSource(videoWithoutItsSound());
  }

  /** Its playlist names H.264 and AAC, its segment has the picture alone. */
  private MediaSource videoWithoutItsSound() {
    return new HlsMediaSource.Factory(
            new DefaultDataSource.Factory(ApplicationProvider.getApplicationContext()))
        .setExtractorFactory(new SoundFormatFirst())
        .createMediaSource(
            MediaItem.fromUri(getClass().getResource("/soundless/main.m3u8").toString()));
  }

  @After
  public void tearDown() {
    player.release();
  }

  private void playUntil(int state) throws InterruptedException {
    player.prepare();
    player.play();
    for (int i = 0; i < 2000 && player.getPlaybackState() != state; i++) {
      Thread.sleep(5);
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5));
    }
    assertEquals(state, player.getPlaybackState());
  }

  @Test
  public void aVideoWithoutTheSoundItsPlaylistNamesPlaysToItsEnd() throws Exception {
    player.addListener(
        new Player.Listener() {
          @Override
          public void onPlayerError(PlaybackException error) {
            errors.add(error);
            assertTrue(MissingSound.playWithout(player, error));
          }
        });

    playUntil(Player.STATE_ENDED);

    assertEquals(1, errors.size());
    assertTrue(picture.sampleBufferReadCount > 0);

    // Once per video.
    assertFalse(MissingSound.playWithout(player, errors.get(0)));
    MissingSound.reset(player);
    assertFalse(
        player.getTrackSelectionParameters().disabledTrackTypes.contains(C.TRACK_TYPE_AUDIO));

    // Told only once the player has its next video: that one keeps its sound.
    player.setMediaSource(videoWithoutItsSound());
    assertFalse(MissingSound.playWithout(player, errors.get(0)));
  }

  @Test
  public void anyOtherErrorIsLeftAlone() {
    assertFalse(
        MissingSound.playWithout(
            player,
            new PlaybackException(
                "no network", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)));
    assertEquals(Player.STATE_IDLE, player.getPlaybackState());
  }
}
