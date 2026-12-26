package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;

import android.net.Uri;
import androidx.media3.common.C;
import androidx.media3.common.PlaybackException;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource.HttpDataSourceException;
import androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException;
import androidx.media3.exoplayer.source.LoadEventInfo;
import androidx.media3.exoplayer.source.MediaLoadData;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo;
import java.io.IOException;
import java.net.UnknownHostException;
import java.util.Collections;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public final class OutageRetryPolicyTest {
  private static final DataSpec SEGMENT = new DataSpec(Uri.parse("https://test/00005.ts"));
  private static final IOException NO_NETWORK =
      new HttpDataSourceException(
          new UnknownHostException(),
          SEGMENT,
          PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
          HttpDataSourceException.TYPE_OPEN);

  private final OutageRetryPolicy policy = new OutageRetryPolicy();

  private long delayMs(int dataType, long startMs, IOException error, int errorCount) {
    return policy.getRetryDelayMsFor(
        new LoadErrorInfo(
            new LoadEventInfo.Builder(
                    LoadEventInfo.getNewId(), SEGMENT, /* elapsedRealtimeMs= */ 0)
                .build(),
            new MediaLoadData(
                dataType,
                C.TRACK_TYPE_DEFAULT,
                /* trackFormat= */ null,
                C.SELECTION_REASON_UNKNOWN,
                /* trackSelectionData= */ null,
                startMs,
                startMs + 2000),
            error,
            errorCount));
  }

  @Test
  public void aLaterSegmentIsAskedForEachSecondOfAnOutage() {
    assertEquals(0, delayMs(C.DATA_TYPE_MEDIA, 8000, NO_NETWORK, 1));
    for (int errorCount = 2; errorCount <= 60; errorCount++) {
      assertEquals(1000, delayMs(C.DATA_TYPE_MEDIA, 8000, NO_NETWORK, errorCount));
    }
    assertEquals(60, policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA));
  }

  @Test
  public void aFirstSegmentAndAPlaylistFailAfterMedia3sOwnRetries() {
    assertEquals(2000, delayMs(C.DATA_TYPE_MEDIA, 0, NO_NETWORK, 3));
    assertEquals(C.TIME_UNSET, delayMs(C.DATA_TYPE_MEDIA, 0, NO_NETWORK, 4));
    assertEquals(3, policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MANIFEST));
  }

  @Test
  public void aServerErrorFailsAfterMedia3sOwnRetries() {
    IOException serverError =
        new InvalidResponseCodeException(
            503, "", null, Collections.emptyMap(), SEGMENT, new byte[0]);
    assertEquals(2000, delayMs(C.DATA_TYPE_MEDIA, 8000, serverError, 3));
    assertEquals(C.TIME_UNSET, delayMs(C.DATA_TYPE_MEDIA, 8000, serverError, 4));
  }
}
