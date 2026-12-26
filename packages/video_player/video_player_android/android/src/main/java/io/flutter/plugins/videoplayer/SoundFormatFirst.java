// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.net.Uri;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory;
import androidx.media3.exoplayer.hls.HlsExtractorFactory;
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor;
import androidx.media3.exoplayer.source.SampleQueue;
import androidx.media3.extractor.AacUtil;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.text.SubtitleParser;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Media3's extractors, except that a video's sound has a format before its first packet.
 *
 * <p>The player decodes nothing of a video until each of its tracks has a format, and a segment's
 * sound gets one from its first packet. That packet comes late: the packager gathers up to 0.7 s of
 * sound in one, so the first frame waited for a third of the first segment (the median; up to all
 * of it), long after its own bytes had arrived. The feed's videos have AAC-LC stereo at 48 kHz.
 * Where that is wrong, the packet corrects it, as at any change of format.
 */
@UnstableApi
final class SoundFormatFirst implements HlsExtractorFactory {
  private static final int SAMPLE_RATE = 48_000;
  private static final int CHANNEL_COUNT = 2;
  private static final Format SOUND_FORMAT =
      new Format.Builder()
          .setContainerMimeType(MimeTypes.VIDEO_MP2T)
          .setSampleMimeType(MimeTypes.AUDIO_AAC)
          .setCodecs("mp4a.40.2")
          .setChannelCount(CHANNEL_COUNT)
          .setSampleRate(SAMPLE_RATE)
          .setInitializationData(
              Collections.singletonList(
                  AacUtil.buildAacLcAudioSpecificConfig(SAMPLE_RATE, CHANNEL_COUNT)))
          .build();

  private final HlsExtractorFactory extractors = new DefaultHlsExtractorFactory();

  @NonNull
  @Override
  public HlsMediaChunkExtractor createExtractor(
      @NonNull Uri uri,
      @NonNull Format format,
      @Nullable List<Format> muxedCaptionFormats,
      @NonNull TimestampAdjuster timestampAdjuster,
      @NonNull Map<String, List<String>> responseHeaders,
      @NonNull ExtractorInput sniffingExtractorInput,
      @NonNull PlayerId playerId)
      throws IOException {
    HlsMediaChunkExtractor extractor =
        extractors.createExtractor(
            uri,
            format,
            muxedCaptionFormats,
            timestampAdjuster,
            responseHeaders,
            sniffingExtractorInput,
            playerId);
    // The playlist names the variant's codecs. Without them, or with other sound, the player makes
    // its tracks from the segment's own formats.
    return MimeTypes.AUDIO_AAC.equals(MimeTypes.getAudioMediaMimeType(format.codecs))
            && !extractor.isPackedAudioExtractor()
        ? new SoundFormatFirstExtractor(extractor)
        : extractor;
  }

  @NonNull
  @Override
  public HlsExtractorFactory setSubtitleParserFactory(@NonNull SubtitleParser.Factory factory) {
    extractors.setSubtitleParserFactory(factory);
    return this;
  }

  @NonNull
  @Override
  public HlsExtractorFactory experimentalParseSubtitlesDuringExtraction(boolean parse) {
    extractors.experimentalParseSubtitlesDuringExtraction(parse);
    return this;
  }

  @NonNull
  @Override
  public Format getOutputTextFormat(@NonNull Format sourceFormat) {
    return extractors.getOutputTextFormat(sourceFormat);
  }

  private static final class SoundFormatFirstExtractor implements HlsMediaChunkExtractor {
    private final HlsMediaChunkExtractor extractor;

    SoundFormatFirstExtractor(@NonNull HlsMediaChunkExtractor extractor) {
      this.extractor = extractor;
    }

    @Override
    public void init(@NonNull ExtractorOutput output) {
      extractor.init(new SoundFormatFirstOutput(output));
    }

    @Override
    public boolean read(@NonNull ExtractorInput input) throws IOException {
      return extractor.read(input);
    }

    @Override
    public boolean isPackedAudioExtractor() {
      return extractor.isPackedAudioExtractor();
    }

    @Override
    public boolean isReusable() {
      return extractor.isReusable();
    }

    @NonNull
    @Override
    public HlsMediaChunkExtractor recreate() {
      return new SoundFormatFirstExtractor(extractor.recreate());
    }

    @Override
    public void onTruncatedSegmentParsed() {
      extractor.onTruncatedSegmentParsed();
    }
  }

  private static final class SoundFormatFirstOutput implements ExtractorOutput {
    private final ExtractorOutput output;
    @Nullable private SampleQueue sound;

    SoundFormatFirstOutput(@NonNull ExtractorOutput output) {
      this.output = output;
    }

    @NonNull
    @Override
    public TrackOutput track(int id, int type) {
      TrackOutput track = output.track(id, type);
      if (type == C.TRACK_TYPE_AUDIO && track instanceof SampleQueue) {
        sound = (SampleQueue) track;
      }
      return track;
    }

    @Override
    public void endTracks() {
      // A later segment's extractor (another quality) writes to the same queue, which keeps the
      // format it has.
      if (sound != null && sound.getUpstreamFormat() == null) {
        sound.format(SOUND_FORMAT);
      }
      output.endTracks();
    }

    @Override
    public void seekMap(@NonNull SeekMap seekMap) {
      output.seekMap(seekMap);
    }
  }
}
