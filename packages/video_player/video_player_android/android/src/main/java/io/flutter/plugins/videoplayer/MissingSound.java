// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.hls.SampleQueueMappingException;
import androidx.media3.exoplayer.source.MediaSource;

/**
 * Plays videos whose playlist names a sound that their segments have not got, as some recorded
 * without sound have it (7 of 1,885 clips). Media3 ends them with an error before their first frame,
 * each time they are loaded.
 */
@OptIn(markerClass = UnstableApi.class)
final class MissingSound {
  private MissingSound() {}

  /**
   * If that is the {@code error}, loads the video again without its sound track. Returns false for
   * any other error, and if the video failed without the track too.
   */
  static boolean playWithout(@NonNull ExoPlayer player, @NonNull PlaybackException error) {
    if (!(error.getCause() instanceof SampleQueueMappingException)
        || isSoundOff(player)
        || isOfLastVideo(player, error)) {
      return false;
    }
    setSoundOff(player, true);
    player.prepare();
    return true;
  }

  /** An error of the video before reaches a player that was given its next one meanwhile. */
  private static boolean isOfLastVideo(ExoPlayer player, PlaybackException error) {
    if (!(error instanceof ExoPlaybackException)) return false;
    MediaSource.MediaPeriodId period = ((ExoPlaybackException) error).mediaPeriodId;
    return period != null
        && player.getCurrentTimeline().getIndexOfPeriod(period.periodUid) == C.INDEX_UNSET;
  }

  /** For a player's next video. */
  static void reset(@NonNull ExoPlayer player) {
    if (isSoundOff(player)) setSoundOff(player, false);
  }

  private static boolean isSoundOff(ExoPlayer player) {
    return player.getTrackSelectionParameters().disabledTrackTypes.contains(C.TRACK_TYPE_AUDIO);
  }

  private static void setSoundOff(ExoPlayer player, boolean isOff) {
    player.setTrackSelectionParameters(
        player
            .getTrackSelectionParameters()
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, isOff)
            .build());
  }
}
