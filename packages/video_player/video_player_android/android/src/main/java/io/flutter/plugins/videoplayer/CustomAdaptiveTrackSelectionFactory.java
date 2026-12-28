package io.flutter.plugins.videoplayer;

import androidx.annotation.OptIn;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.util.Clock;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection;
import androidx.media3.exoplayer.upstream.BandwidthMeter;

import com.google.common.collect.ImmutableList;

import java.util.concurrent.atomic.AtomicBoolean;

@UnstableApi
public class CustomAdaptiveTrackSelectionFactory extends AdaptiveTrackSelection.Factory {

    // Changed by a pooled player for each video it loads (setVideo); read on its playback thread.
    private volatile String assetUrl;
    private volatile CacheDataSourceFactory cacheDataSourceFactory;
    private final VideoPlayerLoggerOptions loggerOptions;
    private volatile VideoPlayerBufferOptions bufferOptions;
    // A selection is made for each repeat of a video too.
    private volatile AtomicBoolean isPastStart = new AtomicBoolean();

    public CustomAdaptiveTrackSelectionFactory(String assetUrl, CacheDataSourceFactory cacheDataSourceFactory, VideoPlayerLoggerOptions loggerOptions, VideoPlayerBufferOptions bufferOptions) {
        this.assetUrl = assetUrl;
        this.cacheDataSourceFactory = cacheDataSourceFactory;
        this.loggerOptions = loggerOptions;
        this.bufferOptions = bufferOptions;
    }

    /** The video a pooled player loads next ({@link PooledPlayer}), set before it prepares it. */
    void setVideo(String assetUrl, CacheDataSourceFactory cacheDataSourceFactory, VideoPlayerBufferOptions bufferOptions) {
        this.assetUrl = assetUrl;
        this.cacheDataSourceFactory = cacheDataSourceFactory;
        this.bufferOptions = bufferOptions;
        isPastStart = new AtomicBoolean();
    }

    @OptIn(markerClass = UnstableApi.class)
    @Override
    protected AdaptiveTrackSelection createAdaptiveTrackSelection(
            TrackGroup group,
            int[] tracks,
            int type,
            BandwidthMeter bandwidthMeter,
            ImmutableList<AdaptiveTrackSelection.AdaptationCheckpoint> adaptationCheckpoints) {

        return new CustomAdaptiveTrackSelection(
                group,
                tracks,
                type,
                bandwidthMeter,
                bufferOptions.minDurationForQualityIncreaseMs,
                bufferOptions.maxDurationForQualityDecreaseMs,
                bufferOptions.minDurationToRetainAfterDiscardMs,
                bufferOptions.maxWidthToDiscard,
                bufferOptions.maxHeightToDiscard,
                (float) bufferOptions.bandwidthFraction,
                (float) bufferOptions.bufferedFractionToLiveEdgeForQualityIncrease,
                adaptationCheckpoints,
                Clock.DEFAULT,
                assetUrl,
                cacheDataSourceFactory,
                loggerOptions,
                isPastStart
        );  // Pass assetUrl here
    }
}