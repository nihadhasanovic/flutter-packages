// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.net.Uri;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.common.util.Util;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor;
import androidx.media3.exoplayer.source.SampleQueue;
import androidx.media3.exoplayer.upstream.DefaultAllocator;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.DiscardingTrackOutput;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import java.io.ByteArrayInputStream;
import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public final class SoundFormatFirstTest {
  private static final int PACKET = 188;

  /** Holds the tracks a segment has, as the player does. */
  private static final class Tracks implements ExtractorOutput {
    final SampleQueue sound =
        SampleQueue.createWithoutDrm(new DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE));
    final SampleQueue picture =
        SampleQueue.createWithoutDrm(new DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE));
    boolean ended;

    @Override
    public TrackOutput track(int id, int type) {
      return switch (type) {
        case C.TRACK_TYPE_AUDIO -> sound;
        case C.TRACK_TYPE_VIDEO -> picture;
        default -> new DiscardingTrackOutput(); // Captions the picture may carry.
      };
    }

    @Override
    public void endTracks() {
      ended = true;
    }

    @Override
    public void seekMap(SeekMap seekMap) {}
  }

  /**
   * Reads the start of a segment as our packager writes it: the tables that name an H.264 and an AAC
   * track, no packet of either yet.
   */
  private static void readTables(Tracks tracks, String codecs) throws Exception {
    byte[] segment = new byte[5 * PACKET];
    Arrays.fill(segment, (byte) 0xff);
    byte[] empty = Util.getBytesFromHexString("471fff10");
    for (int i = 2; i < 5; i++) {
      System.arraycopy(empty, 0, segment, i * PACKET, empty.length);
    }
    byte[] pat = Util.getBytesFromHexString("474000100000b00d0001c100000001f0002ab104b2");
    byte[] pmt =
        Util.getBytesFromHexString("475000100002b0170001c10000e100f0001be100f0000fe101f0002f44b99b");
    System.arraycopy(pat, 0, segment, 0, pat.length);
    System.arraycopy(pmt, 0, segment, PACKET, pmt.length);

    ByteArrayInputStream bytes = new ByteArrayInputStream(segment);
    ExtractorInput input = new DefaultExtractorInput(bytes::read, 0, segment.length);
    HlsMediaChunkExtractor extractor =
        new SoundFormatFirst()
            .createExtractor(
                Uri.parse("https://cdn.example/abc_720_00001.ts"),
                new Format.Builder().setCodecs(codecs).build(),
                null,
                new TimestampAdjuster(0),
                Collections.emptyMap(),
                input,
                PlayerId.UNSET);
    input.resetPeekPosition();
    extractor.init(tracks);
    while (extractor.read(input)) {}
    assertTrue(tracks.ended);
  }

  @Test
  public void theSoundHasAFormatBeforeItsFirstPacket() throws Exception {
    Tracks tracks = new Tracks();
    readTables(tracks, "avc1.64001f,mp4a.40.2");

    Format format = tracks.sound.getUpstreamFormat();
    assertNotNull(format);
    assertEquals(MimeTypes.AUDIO_AAC, format.sampleMimeType);
    assertEquals(48_000, format.sampleRate);
    assertEquals(2, format.channelCount);
    assertNull(tracks.picture.getUpstreamFormat());
  }

  @Test
  public void soundThePlaylistDoesNotNameKeepsItsOwnFormat() throws Exception {
    for (String codecs : new String[] {null, "avc1.64001f", "avc1.64001f,ac-3"}) {
      Tracks tracks = new Tracks();
      readTables(tracks, codecs);
      assertNull(tracks.sound.getUpstreamFormat());
    }
  }

  @Test
  public void aLaterSegmentLeavesTheFormatTheSoundHas() throws Exception {
    Tracks tracks = new Tracks();
    Format known =
        new Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).setSampleRate(44_100).build();
    tracks.sound.format(known);
    readTables(tracks, "avc1.64001f,mp4a.40.2");

    assertEquals(known, tracks.sound.getUpstreamFormat());
  }
}
