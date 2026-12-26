// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.media3.common.Format;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist.Variant;
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser;
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory;
import androidx.media3.exoplayer.upstream.ParsingLoadable;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

/**
 * Lists the variant ABR starts with first in a video's multivariant playlist. The player loads the
 * first-listed variant's playlist before it prepares, and only then the one ABR picks: with another
 * one listed first, a video not prefetched waited for a playlist it never played (~100 ms at a cold
 * launch, ~215 ms at 5 Mbit/s).
 */
@UnstableApi
final class PlayedVariantFirst implements HlsPlaylistParserFactory {
  private final Context context;
  @Nullable private final CacheDataSourceFactory cache;
  private final String url;

  PlayedVariantFirst(
      @NonNull Context context, @Nullable CacheDataSourceFactory cache, @NonNull String url) {
    this.context = context;
    this.cache = cache;
    this.url = url;
  }

  @NonNull
  @Override
  public ParsingLoadable.Parser<HlsPlaylist> createPlaylistParser() {
    HlsPlaylistParser parser = new HlsPlaylistParser();
    return (uri, input) -> {
      HlsPlaylist playlist = parser.parse(uri, input);
      if (!(playlist instanceof HlsMultivariantPlaylist)) {
        return playlist;
      }
      JSONObject metadata = cache == null ? null : cache.getVideoMetadataJson();
      String videoId = CachedSegmentIndex.videoIdFromAssetUrl(url);
      return reorder(
          (HlsMultivariantPlaylist) playlist,
          ExactHlsSegmentDownloader.bitrateEstimate(context),
          metadata == null || videoId == null ? null : metadata.optJSONObject(videoId));
    };
  }

  @NonNull
  @Override
  public ParsingLoadable.Parser<HlsPlaylist> createPlaylistParser(
      @NonNull HlsMultivariantPlaylist multivariantPlaylist,
      @Nullable HlsMediaPlaylist previousMediaPlaylist) {
    return new HlsPlaylistParser(multivariantPlaylist, previousMediaPlaylist);
  }

  /**
   * {@code playlist} with the variant {@link CustomAdaptiveTrackSelection} picks for the first
   * segment moved to the front: the best one that fits the estimate or has that segment in the
   * cache ({@code cachedSegments}).
   */
  @NonNull
  @VisibleForTesting
  static HlsMultivariantPlaylist reorder(
      @NonNull HlsMultivariantPlaylist playlist,
      long estimateBps,
      @Nullable JSONObject cachedSegments) {
    int[] bitrates = new int[playlist.variants.size()];
    for (int i = 0; i < bitrates.length; i++) {
      bitrates[i] = playlist.variants.get(i).format.bitrate;
    }
    int played = ExactHlsSegmentDownloader.chooseVariantIndex(bitrates, estimateBps);
    for (int i = 0; cachedSegments != null && i < bitrates.length; i++) {
      Format format = playlist.variants.get(i).format;
      if (CustomAdaptiveTrackSelection.isSegmentCached(
              cachedSegments, format.width, format.height, /* chunkIndex= */ 1)
          && bitrates[i] > bitrates[played]) {
        played = i;
      }
    }
    if (played <= 0) {
      return playlist;
    }
    List<Variant> variants = new ArrayList<>(playlist.variants);
    variants.add(0, variants.remove(played));
    return new HlsMultivariantPlaylist(
        playlist.baseUri,
        playlist.tags,
        variants,
        playlist.videos,
        playlist.audios,
        playlist.subtitles,
        playlist.closedCaptions,
        playlist.muxedAudioFormat,
        playlist.muxedCaptionFormats,
        playlist.hasIndependentSegments,
        playlist.variableDefinitions,
        playlist.sessionKeyDrmInitData,
        playlist.contentSteeringInfo);
  }
}
