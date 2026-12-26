// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;

import android.net.Uri;
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

@RunWith(RobolectricTestRunner.class)
public final class PlayedVariantFirstTest {
  // As the backend lists them: the lowest first.
  private static final String MASTER =
      "#EXTM3U\n"
          + "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=360x640\nabc_360.m3u8\n"
          + "#EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=540x960\nabc_540.m3u8\n"
          + "#EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=720x1280\nabc_720.m3u8\n";

  // The player loads the first-listed variant's playlist before it prepares.
  private static String firstListed(long estimateBps, String cachedSegments) throws Exception {
    HlsMultivariantPlaylist playlist =
        (HlsMultivariantPlaylist)
            new HlsPlaylistParser()
                .parse(
                    Uri.parse("https://cdn.example/abc.m3u8"),
                    new ByteArrayInputStream(MASTER.getBytes(StandardCharsets.UTF_8)));
    HlsMultivariantPlaylist reordered =
        PlayedVariantFirst.reorder(
            playlist, estimateBps, cachedSegments == null ? null : new JSONObject(cachedSegments));
    assertEquals(3, reordered.variants.size());
    return reordered.variants.get(0).url.getLastPathSegment();
  }

  @Test
  public void theBestVariantThatFitsTheEstimateComesFirst() throws Exception {
    assertEquals("abc_720.m3u8", firstListed(10_000_000, null));
    assertEquals("abc_540.m3u8", firstListed(2_000_000, null));
    assertEquals("abc_360.m3u8", firstListed(500_000, null));
  }

  @Test
  public void thePlayersPlaylistComesInThatOrder() throws Exception {
    // Only the second fits, whatever the network's estimate.
    String master =
        "#EXTM3U\n"
            + "#EXT-X-STREAM-INF:BANDWIDTH=2000000000,RESOLUTION=720x1280\nabc_720.m3u8\n"
            + "#EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=360x640\nabc_360.m3u8\n";
    HlsMultivariantPlaylist playlist =
        (HlsMultivariantPlaylist)
            new PlayedVariantFirst(
                    RuntimeEnvironment.getApplication(), null, "https://cdn.example/abc.m3u8")
                .createPlaylistParser()
                .parse(
                    Uri.parse("https://cdn.example/abc.m3u8"),
                    new ByteArrayInputStream(master.getBytes(StandardCharsets.UTF_8)));

    assertEquals("abc_360.m3u8", playlist.variants.get(0).url.getLastPathSegment());
  }

  @Test
  public void aBetterVariantOnDiskComesFirst() throws Exception {
    assertEquals("abc_720.m3u8", firstListed(500_000, "{\"720\": [1, 2]}"));
    assertEquals("abc_360.m3u8", firstListed(500_000, "{\"720\": [2]}"));
    assertEquals("abc_720.m3u8", firstListed(10_000_000, "{\"540\": [1]}"));
  }
}
