package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.net.Uri;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.cache.CacheDataSource;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

@RunWith(RobolectricTestRunner.class)
public final class ExactHlsSegmentDownloaderTest {
  @Test
  public void aHandOffWakesADownloadWaitingForThePlayers() throws Exception {
    assertWokenBy(ExactHlsSegmentDownloader::handOff);
  }

  @Test
  public void aCancelWakesADownloadWaitingForThePlayers() throws Exception {
    assertWokenBy(ExactHlsSegmentDownloader::cancel);
  }

  private static void assertWokenBy(Consumer<ExactHlsSegmentDownloader> wake) throws Exception {
    NetworkPriority.setForegroundStarvedForTest(true);
    try {
      ExactHlsSegmentDownloader downloader =
          new ExactHlsSegmentDownloader(
              RuntimeEnvironment.getApplication(),
              new CacheDataSource.Factory(),
              "https://cdn.example/abc.m3u8",
              1);
      Thread waiting = new Thread(downloader::waitForPlayers);
      waiting.start();
      Thread.sleep(30); // within its first pause of NetworkPriority.SAMPLE_INTERVAL_MS
      long start = System.nanoTime();
      wake.accept(downloader);
      waiting.join(1000);
      long ms = (System.nanoTime() - start) / 1_000_000;
      assertFalse(waiting.isAlive());
      assertTrue("woke " + ms + " ms later", ms < 60);
    } finally {
      NetworkPriority.setForegroundStarvedForTest(false);
    }
  }

  /** Whether a download of {@code abc} handed to its player goes on while {@code landed} loads. */
  private static boolean goesOnBesideTheVideoLandedOn(String landed, boolean isHandedOff) {
    NetworkPriority.setTurnUrlForTest(landed);
    try {
      ExactHlsSegmentDownloader downloader =
          new ExactHlsSegmentDownloader(
              RuntimeEnvironment.getApplication(),
              new CacheDataSource.Factory(),
              "https://cdn.example/abc.m3u8",
              1);
      if (isHandedOff) downloader.handOff();
      downloader.waitForPlayers();
      return !downloader.isCanceled();
    } finally {
      NetworkPriority.setTurnUrlForTest(null);
    }
  }

  @Test
  public void aVideoAheadsDownloadStopsWhileTheOneLandedOnCannotPlay() {
    assertFalse(goesOnBesideTheVideoLandedOn("https://cdn.example/landed.m3u8", true));
  }

  @Test
  public void theDownloadOfTheVideoLandedOnGoesOn() {
    assertTrue(goesOnBesideTheVideoLandedOn("https://cdn.example/abc.m3u8", true));
    assertTrue(goesOnBesideTheVideoLandedOn(null, true));
  }

  @Test
  public void aDownloadWithoutAPlayerDoesNotStop() {
    // It waits for the players instead.
    assertTrue(goesOnBesideTheVideoLandedOn("https://cdn.example/landed.m3u8", false));
  }

  @Test
  public void cachesEveryOtherMediaPlaylistWithoutFeedingTheBandwidthMeter() {
    Uri v720 = Uri.parse("https://cdn.example/abc_720.m3u8");
    Uri v540 = Uri.parse("https://cdn.example/abc_540.m3u8");
    Uri v360 = Uri.parse("https://cdn.example/abc_360.m3u8");

    List<DataSpec> specs =
        ExactHlsSegmentDownloader.otherMediaPlaylistSpecs(Arrays.asList(v720, v540, v360), v540);

    assertEquals(2, specs.size());
    assertEquals(v720, specs.get(0).uri);
    assertEquals(v360, specs.get(1).uri);
    for (DataSpec spec : specs) {
      assertTrue(spec.isFlagSet(DataSpec.FLAG_MIGHT_NOT_USE_FULL_NETWORK_SPEED));
      assertTrue(spec.isFlagSet(DataSpec.FLAG_ALLOW_GZIP));
    }
  }

  // Production ladder, highest first: 720p ~4 Mbps, 540p ~2.5 Mbps.
  private static final int[] LADDER = {4_000_000, 2_500_000};

  @Test
  public void picksHighestVariantThatFitsEstimate() {
    // 8 Mbps * 0.85 = 6.8 Mbps budget -> both fit, highest wins.
    assertEquals(0, ExactHlsSegmentDownloader.chooseVariantIndex(LADDER, 8_000_000));
  }

  @Test
  public void picksLowerVariantWhenHigherDoesNotFit() {
    // 3.5 Mbps * 0.85 = 2.975 Mbps -> only the 2.5 Mbps variant fits.
    assertEquals(1, ExactHlsSegmentDownloader.chooseVariantIndex(LADDER, 3_500_000));
  }

  @Test
  public void appliesBandwidthFractionAtTheBoundary() {
    int[] bitrates = {1_000_000};
    // 1_000_000 / 0.85 = 1_176_470.6: just below does not fit, at/above fits (single variant
    // is the fallback anyway, so use two variants to observe the choice).
    int[] two = {1_000_000, 500_000};
    assertEquals(1, ExactHlsSegmentDownloader.chooseVariantIndex(two, 1_176_470));
    assertEquals(0, ExactHlsSegmentDownloader.chooseVariantIndex(two, 1_176_471));
    assertEquals(0, ExactHlsSegmentDownloader.chooseVariantIndex(bitrates, 1));
  }

  @Test
  public void fallsBackToLowestBitrateWhenNothingFits() {
    assertEquals(1, ExactHlsSegmentDownloader.chooseVariantIndex(LADDER, 1_000_000));
    assertEquals(1, ExactHlsSegmentDownloader.chooseVariantIndex(LADDER, 0));
  }

  @Test
  public void worksWithAscendingOrder() {
    int[] ascending = {2_500_000, 4_000_000};
    assertEquals(1, ExactHlsSegmentDownloader.chooseVariantIndex(ascending, 8_000_000));
    assertEquals(0, ExactHlsSegmentDownloader.chooseVariantIndex(ascending, 1_000_000));
  }

  @Test
  public void ignoresUnknownBitratesUnlessAllUnknown() {
    int[] withUnknown = {-1, 2_500_000};
    assertEquals(1, ExactHlsSegmentDownloader.chooseVariantIndex(withUnknown, 100));
    assertEquals(0, ExactHlsSegmentDownloader.chooseVariantIndex(new int[] {-1, -1}, 5_000_000));
  }

  @Test
  public void emptyReturnsMinusOne() {
    assertEquals(-1, ExactHlsSegmentDownloader.chooseVariantIndex(new int[0], 5_000_000));
  }
}
