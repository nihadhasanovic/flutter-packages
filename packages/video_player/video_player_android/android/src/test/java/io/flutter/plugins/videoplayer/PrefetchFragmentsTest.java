package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.net.Uri;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.BaseDataSource;
import androidx.media3.datasource.ByteArrayDataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.FileDataSource;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.CacheWriter;
import androidx.media3.datasource.cache.ContentMetadata;
import androidx.media3.datasource.cache.NoOpCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

@RunWith(RobolectricTestRunner.class)
public final class PrefetchFragmentsTest {
  private static final Uri SEGMENT = Uri.parse("https://cdn.example/abc_720_0.ts");
  private static final int SEGMENT_BYTES = 1_200_000;
  private static final int SENT_BEFORE_THE_STALL = 300 * 1024;

  @Rule public final TemporaryFolder folder = new TemporaryFolder();

  private SimpleCache cache;

  @Before
  public void setUp() throws IOException {
    File dir = folder.newFolder("cache");
    cache =
        new SimpleCache(
            dir,
            new NoOpCacheEvictor(),
            new StandaloneDatabaseProvider(RuntimeEnvironment.getApplication()));
  }

  @After
  public void tearDown() {
    cache.release();
  }

  /** A player reads the segment's start while the prefetch is still downloading the rest. */
  @Test
  public void aPlayerReadsWhatThePrefetchHasWrittenSoFar() throws Exception {
    StallingSegment network = new StallingSegment();
    CacheDataSource.Factory prefetch =
        VideoPlayerPlugin.prefetchCacheDataSourceFactory(cache, () -> network);
    Thread prefetching =
        new Thread(
            () -> {
              try {
                new CacheWriter(
                        prefetch.createDataSourceForDownloading(),
                        ExactHlsSegmentDownloader.segmentDataSpec(SEGMENT, 0, C.LENGTH_UNSET),
                        null,
                        null)
                    .cache();
              } catch (IOException e) {
                throw new RuntimeException(e);
              }
            });
    prefetching.start();
    try {
      assertTrue(network.stalled.await(2, TimeUnit.SECONDS));

      // The player's own source: blocks on the cache while another writer holds the range, and
      // must not reach the network here.
      CacheDataSource player =
          new CacheDataSource(
              cache,
              new FileDataSource(),
              new FileDataSource(),
              null,
              CacheDataSource.FLAG_BLOCK_ON_CACHE,
              null);
      int length = (int) VideoPlayerPlugin.PREFETCH_FRAGMENT_BYTES;
      byte[] read = new byte[length];
      Thread reading =
          new Thread(
              () -> {
                try {
                  player.open(new DataSpec(SEGMENT, 0, length));
                  int done = 0;
                  while (done < length) {
                    int n = player.read(read, done, length - done);
                    if (n == C.RESULT_END_OF_INPUT) break;
                    done += n;
                  }
                  player.close();
                } catch (IOException e) {
                  throw new RuntimeException(e);
                }
              });
      reading.start();
      reading.join(2000);

      assertFalse("the player waited for the whole segment", reading.isAlive());
      assertArrayEquals(Arrays.copyOf(StallingSegment.BYTES, length), read);
    } finally {
      network.resume.countDown();
      prefetching.join(2000);
    }
  }

  /** Asked for whole, the CDN did not have it, and its first byte took ten times as long. */
  @Test
  public void aBigSegmentTheCdnWasAskedForAheadIsAskedForInParts() throws Exception {
    int size = (int) FirstMebibyteDataSource.MEBIBYTE + 1000;
    FirstMebibyteDataSourceTest.FakeServer network =
        new FirstMebibyteDataSourceTest.FakeServer(size);
    PlaylistMemory.setInCdn(SEGMENT);
    try {
      new CacheWriter(
              VideoPlayerPlugin.prefetchCacheDataSourceFactory(cache, () -> network)
                  .createDataSourceForDownloading(),
              ExactHlsSegmentDownloader.segmentDataSpec(SEGMENT, 0, C.LENGTH_UNSET),
              null,
              null)
          .cache();
    } finally {
      PlaylistMemory.clear();
    }

    assertEquals(Arrays.asList("0-1048576", "1048576-" + size), network.asked);
    assertEquals(size, cache.getCachedBytes(SEGMENT.toString(), 0, C.LENGTH_UNSET));
  }

  /** A player that waits for the prefetch's next file waits for less of it on a slow network. */
  @Test
  public void theFilesAreSmallerOnASlowNetwork() throws Exception {
    assertEquals(64 * 1024, firstFileBytes(/* isFastNetwork= */ false, SEGMENT));
    Uri other = Uri.parse("https://cdn.example/def_720_0.ts");
    assertEquals(256 * 1024, firstFileBytes(/* isFastNetwork= */ true, other));
  }

  private long firstFileBytes(boolean isFastNetwork, Uri segment) throws IOException {
    StallingSegment network = new StallingSegment();
    network.resume.countDown();
    NetworkPriority.setFastNetworkForTest(isFastNetwork);
    try {
      new CacheWriter(
              VideoPlayerPlugin.prefetchCacheDataSourceFactory(cache, () -> network)
                  .createDataSourceForDownloading(),
              ExactHlsSegmentDownloader.segmentDataSpec(segment, 0, C.LENGTH_UNSET),
              null,
              null)
          .cache();
    } finally {
      NetworkPriority.setFastNetworkForTest(false);
    }
    return cache.getCachedSpans(segment.toString()).first().length;
  }

  /**
   * Its playlists read, a download has not begun its segment: a player that prepares then loads it.
   */
  @Test
  public void aDownloadBeginsItsSegmentAsItAsksForIt() throws Exception {
    AtomicBoolean begunWithThePlaylists = new AtomicBoolean(true);
    ExactHlsSegmentDownloader download = downloader(new StallingSegment(300 * 1024));
    download.setOnPlaylistsCached(() -> begunWithThePlaylists.set(download.hasBegunSegment()));

    download(download);

    assertFalse(begunWithThePlaylists.get());
    assertTrue(download.hasBegunSegment());
  }

  @Test
  public void onASlowNetworkADownloadAheadTakesTheSegmentsHead() throws Exception {
    download(downloader(new StallingSegment(300 * 1024)));

    assertEquals(256 * 1024, cache.getCachedBytes(SEGMENT.toString(), 0, C.LENGTH_UNSET));
  }

  @Test
  public void onAFastNetworkADownloadAheadTakesTheWholeSegment() throws Exception {
    NetworkPriority.setFastNetworkForTest(true);
    try {
      download(downloader(new StallingSegment(300 * 1024)));
    } finally {
      NetworkPriority.setFastNetworkForTest(false);
    }

    assertEquals(300 * 1024, cache.getCachedBytes(SEGMENT.toString(), 0, C.LENGTH_UNSET));
  }

  /** The player then ends the segment there instead of asking the network for more of it. */
  @Test
  public void aSegmentShorterThanTheHead_isWholeAndItsLengthKnown() throws Exception {
    download(downloader(new StallingSegment(100 * 1024)));

    assertEquals(
        100 * 1024,
        ContentMetadata.getContentLength(cache.getContentMetadata(SEGMENT.toString())));
  }

  /** A download handed to the video's player before its segment began is that player's own load. */
  @Test
  public void aDownloadHandedOver_takesTheWholeSegment() throws Exception {
    ExactHlsSegmentDownloader download = downloader(new StallingSegment(300 * 1024));
    download.handOff();

    download(download);

    assertEquals(300 * 1024, cache.getCachedBytes(SEGMENT.toString(), 0, C.LENGTH_UNSET));
  }

  /** A download of one segment, {@link #SEGMENT}, whose playlist is in memory. */
  private ExactHlsSegmentDownloader downloader(StallingSegment network) {
    network.resume.countDown();
    return new ExactHlsSegmentDownloader(
        RuntimeEnvironment.getApplication(),
        VideoPlayerPlugin.prefetchCacheDataSourceFactory(cache, () -> network),
        "https://cdn.example/abc_720.m3u8",
        1);
  }

  private static void download(ExactHlsSegmentDownloader download) throws IOException {
    String playlist =
        "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2.0,\nabc_720_0.ts\n#EXT-X-ENDLIST\n";
    PlaylistMemory.put(
        Uri.parse("https://cdn.example/abc_720.m3u8"), playlist.getBytes(StandardCharsets.UTF_8));
    try {
      download.download(null);
    } finally {
      PlaylistMemory.clear();
    }
  }

  /** A playlist fetched ahead into memory is written to the cache without a request. */
  @Test
  public void aPlaylistInMemoryIsNotFetchedAgain() throws Exception {
    Uri playlist = Uri.parse("https://example.com/in_memory.m3u8");
    byte[] text = "#EXTM3U".getBytes(StandardCharsets.UTF_8);
    PlaylistMemory.put(playlist, text);
    try {
      CacheDataSource source =
          VideoPlayerPlugin.prefetchCacheDataSourceFactory(
                  cache, () -> new ByteArrayDataSource("from the network".getBytes()))
              .createDataSourceForDownloading();
      new CacheWriter(source, new DataSpec(playlist), null, null).cache();

      assertEquals(text.length, cache.getCachedBytes(playlist.toString(), 0, C.LENGTH_UNSET));
    } finally {
      PlaylistMemory.clear();
    }
  }

  /** A segment from the network that stops after {@link #SENT_BEFORE_THE_STALL} bytes. */
  private static final class StallingSegment extends BaseDataSource {
    final CountDownLatch stalled = new CountDownLatch(1);
    final CountDownLatch resume = new CountDownLatch(1);
    private final int bytes;
    private long position;
    @Nullable private Uri uri;

    StallingSegment() {
      this(SEGMENT_BYTES);
    }

    StallingSegment(int bytes) {
      super(/* isNetwork= */ true);
      this.bytes = bytes;
    }

    static final byte[] BYTES = new byte[SEGMENT_BYTES];

    static {
      for (int i = 0; i < BYTES.length; i++) BYTES[i] = (byte) (i * 31);
    }

    @Override
    public long open(@NonNull DataSpec dataSpec) {
      uri = dataSpec.uri;
      position = dataSpec.position;
      return bytes - position;
    }

    @Override
    public int read(@NonNull byte[] buffer, int offset, int length) throws IOException {
      if (position >= bytes) return C.RESULT_END_OF_INPUT;
      if (position >= SENT_BEFORE_THE_STALL) {
        stalled.countDown();
        try {
          resume.await();
        } catch (InterruptedException e) {
          throw new IOException(e);
        }
      }
      int n = (int) Math.min(length, Math.min(bytes - position, 16 * 1024));
      System.arraycopy(BYTES, (int) position, buffer, offset, n);
      position += n;
      return n;
    }

    @Nullable
    @Override
    public Uri getUri() {
      return uri;
    }

    @Override
    public void close() {}
  }
}
