// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.net.Uri;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSourceUtil;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
@UnstableApi
public class CustomHttpDataSourceTest {
  private static final String PLAYLIST = "#EXTM3U\n#EXTINF:2.0,\nsegment_0.ts\n#EXT-X-ENDLIST\n";

  /** The rest of the playlist {@code from} a position, from a server that always sends all of it. */
  private static String read(int from, long serverLength) throws Exception {
    ByteArrayInputStream body =
        new ByteArrayInputStream(PLAYLIST.getBytes(StandardCharsets.UTF_8));
    HttpDataSource server = mock(HttpDataSource.class);
    when(server.open(any())).thenReturn(serverLength);
    when(server.read(any(), anyInt(), anyInt()))
        .thenAnswer(
            call -> body.read(call.getArgument(0), call.getArgument(1), call.getArgument(2)));
    CustomHttpDataSource source =
        new CustomHttpDataSource(server, new VideoPlayerLoggerOptions(false, false, false, false));

    long length =
        source.open(
            new DataSpec.Builder()
                .setUri(Uri.parse("https://example.com/video.m3u8"))
                .setPosition(from)
                .build());

    assertEquals(
        serverLength == C.LENGTH_UNSET ? serverLength : PLAYLIST.length() - from, length);
    return new String(DataSourceUtil.readToEnd(source), StandardCharsets.UTF_8);
  }

  @Test
  public void theRestOfAPlaylistStartsWhereTheCacheEnded() throws Exception {
    assertEquals(PLAYLIST, read(0, C.LENGTH_UNSET));
    assertEquals(PLAYLIST.substring(10), read(10, C.LENGTH_UNSET));
    assertEquals(PLAYLIST.substring(10), read(10, PLAYLIST.length()));
    assertEquals("", read(PLAYLIST.length(), C.LENGTH_UNSET));
  }
}
