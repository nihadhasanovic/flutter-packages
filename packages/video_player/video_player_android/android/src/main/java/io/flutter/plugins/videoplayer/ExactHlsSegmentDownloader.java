// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.media3.common.C;
import androidx.media3.common.util.NetworkTypeObserver;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.UriUtil;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.CacheWriter;
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser;
import androidx.media3.exoplayer.offline.Downloader;
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter;
import androidx.media3.exoplayer.upstream.ParsingLoadable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Downloads the manifest(s) and exactly the first {@code segmentCount} media segments of an HLS
 * asset into a {@link CacheDataSource}'s cache - no more, regardless of segment duration.
 *
 * <p>Media3's own {@link androidx.media3.exoplayer.hls.offline.HlsDownloader} can only bound a
 * download by {@code setDurationUs}, not by an exact segment count, which makes it imprecise for
 * short, fixed-size cache-priming preloads (a request for 1 segment could pull in 2-3 depending on
 * the stream's actual segment duration). This downloader instead parses the playlist itself -
 * mirroring the segment/init-segment/encryption-key resolution HlsDownloader does internally - and
 * caches only the requested number of segments.
 *
 * <p>Downloads run sequentially on the calling thread; callers should invoke {@link #download}
 * from a background executor.
 */
@UnstableApi
final class ExactHlsSegmentDownloader implements Downloader {
  private static final int BUFFER_SIZE_BYTES = 128 * 1024;

  /**
   * How much of a segment is downloaded ahead on a slow network: a first frame needs 60-170 KB, and
   * at 5 Mbit/s whole segments kept the link from the videos swiped to next. The player loads the
   * rest once the video is played.
   */
  @VisibleForTesting static final long SLOW_NETWORK_SEGMENT_BYTES = 256 * 1024;

  /** Fraction of the bandwidth estimate a variant's bitrate may use; matches ABR's default. */
  static final double BANDWIDTH_FRACTION = 0.85;

  private static final Pattern VARIANT_LABEL_PATTERN = Pattern.compile("_([0-9]+)\\.m3u8$");

  private final Context context;

  private final CacheDataSource.Factory cacheDataSourceFactory;
  private final Uri playlistUri;
  private final int segmentCount;

  private volatile boolean segmentBegun;
  private volatile boolean canceled;
  private volatile boolean handedOff;
  @Nullable private volatile CacheWriter currentWriter;
  @Nullable private Runnable onPlaylistsCached;
  /** Wakes a download waiting for the players when it is canceled or handed off. */
  private final Object waitSignal = new Object();

  ExactHlsSegmentDownloader(
      Context context,
      CacheDataSource.Factory cacheDataSourceFactory,
      String playlistUri,
      int segmentCount) {
    this.context = context.getApplicationContext() != null ? context.getApplicationContext() : context;
    this.cacheDataSourceFactory = cacheDataSourceFactory;
    this.playlistUri = Uri.parse(playlistUri);
    this.segmentCount = Math.max(segmentCount, 1);
  }

  @Override
  public void download(@Nullable ProgressListener progressListener) throws IOException {
    if (canceled) {
      return;
    }
    final long startMs = SystemClock.elapsedRealtime();
    final boolean vpm = Vpm.isEnabled();
    try {
      downloadInternal(vpm);
    } finally {
      if (vpm) {
        Vpm.log(
            "prefetch end file=" + playlistUri.getLastPathSegment()
                + " ms=" + (SystemClock.elapsedRealtime() - startMs)
                + " yielded=" + yieldedMs
                + " canceled=" + (canceled ? 1 : 0)
                + " handedOff=" + (handedOff ? 1 : 0));
      }
    }
  }

  private void downloadInternal(boolean vpm) throws IOException {
    CacheDataSource dataSource = cacheDataSourceFactory.createDataSourceForDownloading();
    HlsPlaylistParser playlistParser = new HlsPlaylistParser();

    HlsPlaylist playlist =
        ParsingLoadable.load(dataSource, playlistParser, playlistUri, C.DATA_TYPE_MANIFEST);

    List<DataSpec> dataSpecs = new ArrayList<>();
    dataSpecs.add(getCompressibleDataSpec(playlistUri));

    List<DataSpec> otherPlaylists = new ArrayList<>();
    HlsMediaPlaylist mediaPlaylist;
    if (playlist instanceof HlsMultivariantPlaylist) {
      // Cache the variant ABR is most likely to pick at playback time: the highest-bitrate
      // variant that fits the current bandwidth estimate, else the lowest one. The segments
      // are recorded in CachedSegmentIndex below, so playback's ABR prefers them.
      List<HlsMultivariantPlaylist.Variant> variants = ((HlsMultivariantPlaylist) playlist).variants;
      long estimate = bitrateEstimate(context);
      int[] bitrates = new int[variants.size()];
      for (int i = 0; i < bitrates.length; i++) {
        bitrates[i] = variants.get(i).format.bitrate;
      }
      int chosen = chooseVariantIndex(bitrates, estimate);
      Uri mediaPlaylistUri =
          chosen >= 0
              ? variants.get(chosen).url
              : ((HlsMultivariantPlaylist) playlist).mediaPlaylistUrls.get(0);
      if (vpm) {
        Vpm.log(
            "prefetch start file=" + playlistUri.getLastPathSegment()
                + " variant=" + variantLabel(mediaPlaylistUri)
                + " bps=" + (chosen >= 0 ? bitrates[chosen] : -1)
                + " est=" + estimate
                + " segs=" + segmentCount);
      }
      dataSpecs.add(getCompressibleDataSpec(mediaPlaylistUri));
      // ABR may pick another variant at playback time: cache them all, or a start with its
      // segments on disk still waits for the network. Last, as the player loads the chosen one's
      // first (PlayedVariantFirst).
      otherPlaylists =
          otherMediaPlaylistSpecs(
              ((HlsMultivariantPlaylist) playlist).mediaPlaylistUrls, mediaPlaylistUri);
      mediaPlaylist =
          (HlsMediaPlaylist)
              ParsingLoadable.load(
                  dataSource, playlistParser, mediaPlaylistUri, C.DATA_TYPE_MANIFEST);
    } else {
      mediaPlaylist = (HlsMediaPlaylist) playlist;
      if (vpm) {
        Vpm.log(
            "prefetch start file=" + playlistUri.getLastPathSegment()
                + " variant=media bps=-1 est=-1 segs=" + segmentCount);
      }
    }

    if (onPlaylistsCached != null) {
      onPlaylistsCached.run();
    }

    List<HlsMediaPlaylist.Segment> hlsSegments = mediaPlaylist.segments;
    int limit = Math.min(segmentCount, hlsSegments.size());
    HashSet<Uri> seenEncryptionKeyUris = new HashSet<>();
    @Nullable HlsMediaPlaylist.Segment lastInitSegment = null;
    for (int i = 0; i < limit; i++) {
      HlsMediaPlaylist.Segment segment = hlsSegments.get(i);
      HlsMediaPlaylist.Segment initSegment = segment.initializationSegment;
      if (initSegment != null && initSegment != lastInitSegment) {
        lastInitSegment = initSegment;
        addSegmentDataSpec(mediaPlaylist.baseUri, initSegment, seenEncryptionKeyUris, dataSpecs);
      }
      addSegmentDataSpec(mediaPlaylist.baseUri, segment, seenEncryptionKeyUris, dataSpecs);
    }
    dataSpecs.addAll(otherPlaylists);

    // Pauses between reads while the video on screen is short of buffer (see NetworkPriority).
    // Holding off reading also holds off the download, as the socket's receive window fills.
    CacheWriter.ProgressListener yieldToPlayers =
        (requestLength, bytesCached, newBytesCached) -> waitForPlayers();
    for (DataSpec dataSpec : dataSpecs) {
      waitForPlayers();
      if (canceled) {
        break;
      }
      if (dataSpec.isFlagSet(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)) {
        segmentBegun = true;
        if (!handedOff && !NetworkPriority.isFastNetwork()) {
          dataSpec = headOf(dataSpec);
        }
      }
      CacheWriter writer =
          new CacheWriter(dataSource, dataSpec, new byte[BUFFER_SIZE_BYTES], yieldToPlayers);
      currentWriter = writer;
      try {
        writer.cache();
      } finally {
        currentWriter = null;
      }
      // Fully cached (cache() returns normally; cancellation throws). Record media segments so
      // ABR at playback time knows this variant's segments are available.
      String fileName = dataSpec.uri.getLastPathSegment();
      if (fileName != null && fileName.endsWith(".ts")) {
        CachedSegmentIndex.record(context, dataSpec.uri.getPath());
      }
    }
  }

  /** Total time this download waited for the video on screen, for the VPM log. */
  private long yieldedMs;

  @VisibleForTesting
  void waitForPlayers() {
    // Its video is ahead and waits: its player goes on with it at its turn.
    if (handedOff && NetworkPriority.shouldAheadVideoWait(playlistUri.toString())) {
      cancel();
      return;
    }
    try {
      long waited =
          NetworkPriority.awaitPlayers(
              new NetworkPriority.Canceled() {
                @Override
                public boolean isCanceled() {
                  return canceled || handedOff;
                }

                @Override
                public void pause(long ms) throws InterruptedException {
                  synchronized (waitSignal) {
                    if (!canceled && !handedOff) {
                      waitSignal.wait(ms);
                    }
                  }
                }
              });
      if (waited > 0) {
        yieldedMs += waited;
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public void cancel() {
    canceled = true;
    CacheWriter writer = currentWriter;
    if (writer != null) {
      writer.cancel();
    }
    wake();
  }

  /** Runs {@code action} once the playlists the video's player reads first are in the cache. */
  void setOnPlaylistsCached(@NonNull Runnable action) {
    onPlaylistsCached = action;
  }

  /**
   * Whether this download asked for a segment: until then it waits in a queue or for the players, or
   * reads playlists.
   */
  boolean hasBegunSegment() {
    return segmentBegun;
  }

  /**
   * The video got a player, which reads the same cache: the download goes on to its end without
   * waiting for the players, as a load of the video on screen. Stopped mid-segment instead, it
   * kept the player waiting on the segment's cache lock until the stop landed (up to {@link
   * NetworkPriority#SAMPLE_INTERVAL_MS} later), and the player then fetched the rest itself. That
   * is right for a video ahead while the one the user is on needs a slow network for itself: there
   * the download stops.
   */
  void handOff() {
    handedOff = true;
    wake();
  }

  @VisibleForTesting
  boolean isHandedOff() {
    return handedOff;
  }

  private void wake() {
    synchronized (waitSignal) {
      waitSignal.notifyAll();
    }
  }

  /**
   * The bandwidth meter's estimate. The meter learns the type of network on the main thread, which
   * a launch keeps busy, and says 1 Mbit/s until then: the lowest quality was downloaded, and the
   * player then loaded another one. Meanwhile, what it says once it knows.
   */
  static long bitrateEstimate(@NonNull Context context) {
    if (NetworkTypeObserver.getInstance(context).getNetworkType() != C.NETWORK_TYPE_UNKNOWN) {
      return SharedBandwidthMeter.get(context).getBitrateEstimate();
    }
    ConnectivityManager connectivity = context.getSystemService(ConnectivityManager.class);
    boolean isMetered = connectivity == null || connectivity.isActiveNetworkMetered();
    DefaultBandwidthMeter meter = SharedBandwidthMeter.builder(context).build();
    meter.setNetworkTypeOverride(isMetered ? C.NETWORK_TYPE_4G : C.NETWORK_TYPE_WIFI);
    return meter.getBitrateEstimate();
  }

  /**
   * Chooses which variant to cache: the index of the highest-bitrate entry of {@code bitrates}
   * within {@link SharedBandwidthMeter#startBudgetBps}, falling back to the lowest-bitrate
   * entry when none fits (or the estimate is unknown). Entries with an unknown bitrate
   * ({@code <= 0}) are only chosen when no entry has a known bitrate (then index 0). Returns -1
   * for an empty array.
   */
  @VisibleForTesting
  static int chooseVariantIndex(@NonNull int[] bitrates, long estimateBps) {
    if (bitrates.length == 0) {
      return -1;
    }
    double budget = SharedBandwidthMeter.startBudgetBps(estimateBps);
    int bestFit = -1;
    int lowest = -1;
    for (int i = 0; i < bitrates.length; i++) {
      int bitrate = bitrates[i];
      if (bitrate <= 0) {
        continue;
      }
      if (lowest < 0 || bitrate < bitrates[lowest]) {
        lowest = i;
      }
      if (bitrate <= budget && (bestFit < 0 || bitrate > bitrates[bestFit])) {
        bestFit = i;
      }
    }
    if (bestFit >= 0) {
      return bestFit;
    }
    return lowest >= 0 ? lowest : 0;
  }

  /** The variant label from a media playlist URL ({@code <id>_720.m3u8} -> {@code 720}). */
  private static String variantLabel(Uri mediaPlaylistUri) {
    String name = mediaPlaylistUri.getLastPathSegment();
    if (name != null) {
      Matcher matcher = VARIANT_LABEL_PATTERN.matcher(name);
      if (matcher.find()) {
        return matcher.group(1);
      }
    }
    return String.valueOf(name);
  }

  boolean isCanceled() {
    return canceled;
  }

  @Override
  public void remove() {
    // Tier A preloads aren't protected/exported content - the cache's own eviction policy
    // manages them, so there's nothing to explicitly remove here.
  }

  private static void addSegmentDataSpec(
      String baseUri,
      HlsMediaPlaylist.Segment segment,
      HashSet<Uri> seenEncryptionKeyUris,
      List<DataSpec> out) {
    if (segment.fullSegmentEncryptionKeyUri != null) {
      Uri keyUri = UriUtil.resolveToUri(baseUri, segment.fullSegmentEncryptionKeyUri);
      if (seenEncryptionKeyUris.add(keyUri)) {
        out.add(getCompressibleDataSpec(keyUri));
      }
    }
    Uri segmentUri = UriUtil.resolveToUri(baseUri, segment.url);
    out.add(segmentDataSpec(segmentUri, segment.byteRangeOffset, segment.byteRangeLength));
  }

  /**
   * A segment's data spec. It lets the cache split the segment into files of the prefetch's
   * fragment size (VideoPlayerPlugin.PREFETCH_FRAGMENT_BYTES), which the cache writes only for data
   * specs that allow it.
   */
  @VisibleForTesting
  static DataSpec segmentDataSpec(@NonNull Uri uri, long offset, long length) {
    return new DataSpec.Builder()
        .setUri(uri)
        .setPosition(offset)
        .setLength(length)
        .setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
        .build();
  }

  /** The first {@link #SLOW_NETWORK_SEGMENT_BYTES} of {@code segment}, or all of a shorter one. */
  @VisibleForTesting
  static DataSpec headOf(@NonNull DataSpec segment) {
    return segment.length != C.LENGTH_UNSET && segment.length <= SLOW_NETWORK_SEGMENT_BYTES
        ? segment
        : segment.subrange(0, SLOW_NETWORK_SEGMENT_BYTES);
  }

  /**
   * Data specs for every media playlist except {@code chosen}. They are flagged so the shared
   * bandwidth meter skips them: a 1 KB body read in a millisecond or two is a noisy sample that
   * could move the variant ABR picks.
   */
  @VisibleForTesting
  static List<DataSpec> otherMediaPlaylistSpecs(
      @NonNull List<Uri> mediaPlaylistUrls, @NonNull Uri chosen) {
    List<DataSpec> specs = new ArrayList<>();
    for (Uri uri : mediaPlaylistUrls) {
      if (!uri.equals(chosen)) {
        specs.add(
            new DataSpec.Builder()
                .setUri(uri)
                .setFlags(DataSpec.FLAG_ALLOW_GZIP | DataSpec.FLAG_MIGHT_NOT_USE_FULL_NETWORK_SPEED)
                .build());
      }
    }
    return specs;
  }

  private static DataSpec getCompressibleDataSpec(Uri uri) {
    return new DataSpec.Builder().setUri(uri).setFlags(DataSpec.FLAG_ALLOW_GZIP).build();
  }
}
