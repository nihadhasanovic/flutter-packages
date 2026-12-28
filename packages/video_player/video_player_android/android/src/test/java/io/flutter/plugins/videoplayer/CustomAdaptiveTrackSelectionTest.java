package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.net.Uri;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.TrackGroup;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.exoplayer.source.chunk.MediaChunk;
import androidx.media3.exoplayer.source.chunk.MediaChunkIterator;
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection;
import androidx.media3.exoplayer.upstream.BandwidthMeter;
import com.google.common.collect.ImmutableList;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public final class CustomAdaptiveTrackSelectionTest {
  private static JSONObject entry() throws Exception {
    return new JSONObject()
        .put("720", new JSONArray().put(1).put(2))
        .put("540", new JSONArray().put(3));
  }

  @Test
  public void matchesByWidthFirst() throws Exception {
    assertTrue(CustomAdaptiveTrackSelection.isSegmentCached(entry(), 720, 1280, 2));
    assertTrue(CustomAdaptiveTrackSelection.isSegmentCached(entry(), 540, 960, 3));
  }

  @Test
  public void fallsBackToShortSideForLandscapeFormats() throws Exception {
    // 1280x720: width key "1280" is absent, short side "720" is present.
    assertTrue(CustomAdaptiveTrackSelection.isSegmentCached(entry(), 1280, 720, 1));
    assertFalse(CustomAdaptiveTrackSelection.isSegmentCached(entry(), 1280, 720, 3));
  }

  @Test
  public void notCachedWhenSegmentOrVariantMissing() throws Exception {
    assertFalse(CustomAdaptiveTrackSelection.isSegmentCached(entry(), 720, 1280, 3));
    assertFalse(CustomAdaptiveTrackSelection.isSegmentCached(entry(), 360, 640, 1));
  }

  private static Format format(int width, int height, int bitrate) {
    return new Format.Builder().setWidth(width).setHeight(height).setAverageBitrate(bitrate).build();
  }

  private static final Format HD = format(720, 1280, 2_700_000);
  private static final Format SD = format(540, 960, 1_400_000);

  private final BandwidthMeter meter = mock(BandwidthMeter.class);
  private final CustomAdaptiveTrackSelectionFactory factory = factory();

  private static CustomAdaptiveTrackSelectionFactory factory() {
    VideoPlayerLoggerOptions logs = new VideoPlayerLoggerOptions(false, false, false, false);
    return new CustomAdaptiveTrackSelectionFactory(
        "https://cdn/a.m3u8", null, logs, new VideoPlayerBufferOptions());
  }

  private AdaptiveTrackSelection selection() {
    return factory.createAdaptiveTrackSelection(
        new TrackGroup(HD, SD), new int[] {0, 1}, /* type= */ 0, meter, ImmutableList.of());
  }

  /** The quality of the segment after {@code loaded}, a video's first one of 4 s, or of that one. */
  private static Format next(AdaptiveTrackSelection selection, @Nullable Format loaded) {
    List<MediaChunk> queue =
        loaded == null ? Collections.emptyList() : Collections.singletonList(firstSegment(loaded));
    MediaChunkIterator[] iterators = {MediaChunkIterator.EMPTY, MediaChunkIterator.EMPTY};
    selection.updateSelectedTrack(0, loaded == null ? 0 : 4_000_000, C.TIME_UNSET, queue, iterators);
    return selection.getSelectedFormat();
  }

  private static MediaChunk firstSegment(Format format) {
    return new MediaChunk(
        mock(DataSource.class),
        new DataSpec(Uri.EMPTY),
        format,
        C.SELECTION_REASON_INITIAL,
        /* trackSelectionData= */ null,
        /* startTimeUs= */ 0,
        /* endTimeUs= */ 4_000_000,
        /* chunkIndex= */ 0,
        null) {
      @Override
      public boolean isLoadCompleted() {
        return true;
      }

      @Override
      public void cancelLoad() {}

      @Override
      public void load() {}
    };
  }

  @After
  public void tearDown() {
    SharedBandwidthMeter.isMeasured = false;
  }

  @Test
  public void onASlowNetwork_onlyAVideosFirstSegmentIsInALowerQuality() {
    when(meter.getBitrateEstimate()).thenReturn(5_000_000L);
    SharedBandwidthMeter.isMeasured = true;

    AdaptiveTrackSelection first = selection();
    assertEquals(SD, next(first, null));
    assertEquals(HD, next(first, SD));
    // The same video from its start again.
    assertEquals(HD, next(selection(), null));

    factory.setVideo("https://cdn/b.m3u8", null, new VideoPlayerBufferOptions());
    assertEquals(SD, next(selection(), null));
  }

  @Test
  public void aNetworkNotKnownToBeSlow_startsInTheBestQuality() {
    when(meter.getBitrateEstimate()).thenReturn(5_000_000L);
    assertEquals(HD, next(selection(), null));

    SharedBandwidthMeter.isMeasured = true;
    when(meter.getBitrateEstimate()).thenReturn(SharedBandwidthMeter.SLOW_NETWORK_BPS);
    assertEquals(HD, next(selection(), null));
  }
}
