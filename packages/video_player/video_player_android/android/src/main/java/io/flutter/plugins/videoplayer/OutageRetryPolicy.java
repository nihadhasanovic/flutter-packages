// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;
import androidx.media3.common.C;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.HttpDataSource.HttpDataSourceException;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;

/**
 * Keeps asking for the next segment of a video that has begun while there is no network, so the
 * video plays on by itself once the network is back.
 *
 * <p>Media3 gives a load up for good after its fourth failure, 3 s into an outage, and reports it
 * only when the buffer runs dry: a video with 14 s buffered froze although the network had been
 * back for 2 s, and one that ran dry waited up to 4 s more for the app's next retry.
 *
 * <p>A video's first segment, its playlists and any other failure keep Media3's own limits: the app
 * loads a video that failed to start again itself.
 */
@UnstableApi
final class OutageRetryPolicy extends DefaultLoadErrorHandlingPolicy {
  @VisibleForTesting static final long MAX_DELAY_MS = 1000;

  /** About a minute: a video left meanwhile does not ask forever. */
  @VisibleForTesting static final int MAX_RETRIES = 60;

  @Override
  public int getMinimumLoadableRetryCount(int dataType) {
    return dataType == C.DATA_TYPE_MEDIA
        ? MAX_RETRIES
        : super.getMinimumLoadableRetryCount(dataType);
  }

  @Override
  public long getRetryDelayMsFor(@NonNull LoadErrorInfo info) {
    final long delayMs = super.getRetryDelayMsFor(info);
    if (delayMs == C.TIME_UNSET) {
      return delayMs;
    }
    if (isOutage(info)) {
      return Math.min(delayMs, MAX_DELAY_MS);
    }
    return info.errorCount > super.getMinimumLoadableRetryCount(info.mediaLoadData.dataType)
        ? C.TIME_UNSET
        : delayMs;
  }

  private static boolean isOutage(@NonNull LoadErrorInfo info) {
    if (info.mediaLoadData.dataType != C.DATA_TYPE_MEDIA
        || info.mediaLoadData.mediaStartTimeMs <= 0
        || !(info.exception instanceof HttpDataSourceException)) {
      return false;
    }
    final int reason = ((HttpDataSourceException) info.exception).reason;
    return reason == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        || reason == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT;
  }
}
