package io.flutter.plugins.videoplayer;

import android.content.Context;
import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.TransferListener;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.CacheKeyFactory;
import androidx.media3.datasource.FileDataSource;
import androidx.media3.datasource.cache.CacheDataSink;
import androidx.media3.datasource.okhttp.OkHttpDataSource;

import org.json.JSONObject;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;

@UnstableApi
public class CacheDataSourceFactory implements DataSource.Factory {
    private static final String TAG = "CustomCacheSource";
    private final Context context;
    private final long maxFileSize, maxCacheSize;
    private final String cacheDirectory;
    private final String assetUrl;
    private volatile JSONObject videoMetadataJson;
    // Uptime of the last attempt to read the metadata file while it was missing. Prefetch
    // (ExactHlsSegmentDownloader) may write the file after this player was created, so a missing
    // file is looked for again, at most once per METADATA_RETRY_INTERVAL_MS.
    private volatile long lastMetadataLoadAttemptMs = -1;
    private static final long METADATA_RETRY_INTERVAL_MS = 1000;
    private final CustomLogger customLogger;
    private final VideoPlayerLoggerOptions loggerOptions;

    private final DefaultHttpDataSource.Factory defaultHttpDataSourceFactory;
    private final CustomHttpDataSource.Factory customFactory;
    private final Map<String, String> httpHeaders;

    /**
     * A silent address is given up after this for the next one, not after Media3's 8 s. The read
     * timeout stays at 8 s: on a slow network an answer takes 3-8 s.
     */
    private static final int CONNECT_TIMEOUT_MS = 5000;

    /**
     * The same for the second request. Android repeats a connection attempt without an answer after
     * 1 s and the next time only 2 s later: with a new attempt every 2 s one goes out each second,
     * and a network that is back is used within a second.
     */
    private static final int SECOND_CONNECT_TIMEOUT_MS = 2000;

    /** Set for a player whose slow requests are asked again ({@link HedgedDataSource}). */
    @Nullable private BooleanSupplier isStarting, isWaitedFor;

    @OptIn(markerClass = UnstableApi.class)
    CacheDataSourceFactory(Context context, long maxCacheSize, long maxFileSize, String cacheDirectory, String assetUrl, VideoPlayerLoggerOptions loggerOptions, Map<String, String> httpHeaders) {
        super();
        this.context = context;
        this.maxCacheSize = maxCacheSize;
        this.maxFileSize = maxFileSize;
        this.cacheDirectory = cacheDirectory;
        this.assetUrl = assetUrl;
        this.loggerOptions = loggerOptions;
        this.httpHeaders = httpHeaders;

        defaultHttpDataSourceFactory = new DefaultHttpDataSource.Factory();
        defaultHttpDataSourceFactory.setUserAgent("ExoPlayer");
        defaultHttpDataSourceFactory.setAllowCrossProtocolRedirects(true);
        defaultHttpDataSourceFactory.setConnectTimeoutMs(CONNECT_TIMEOUT_MS);
        defaultHttpDataSourceFactory.setDefaultRequestProperties(httpHeaders);

        customFactory = new CustomDataSourceFactory(defaultHttpDataSourceFactory, loggerOptions);

        customLogger = new CustomLogger(TAG, loggerOptions.enableCacheDataSourceLogs);
    }

    /**
     * Reads this asset's metadata file once. Called lazily (not from the constructor, which runs on
     * the platform thread for every player) and at most once per factory.
     */
    private void loadVideoMetadata() {
        try {
            String videoId = CachedSegmentIndex.videoIdFromAssetUrl(assetUrl);
            if (videoId == null) {
                if (customLogger.isEnabled()) {
                    customLogger.logW("Video ID could not be extracted from assetUrl: " + assetUrl);
                }
                return;
            }

            JSONObject loaded = CachedSegmentIndex.readMetadata(context, videoId);
            if (loaded == null) {
                if (customLogger.isEnabled()) {
                    customLogger.logW("Metadata file not found for video ID: " + videoId);
                }
                return;
            }

            // A transfer-listener update may have arrived first; it already includes the file's
            // contents, so don't overwrite it.
            if (videoMetadataJson == null) {
                videoMetadataJson = loaded;
            }
            if (customLogger.isEnabled()) {
                customLogger.logD("Loaded metadata for video ID: " + videoId + " → " + loaded);
            }
        } catch (Exception e) {
            customLogger.logE("Failed to load video metadata: " + e.getMessage(), e);
        }
    }

    @Nullable
    public JSONObject getVideoMetadataJson() {
        JSONObject json = videoMetadataJson;
        if (json != null) {
            return json;
        }
        long now = android.os.SystemClock.uptimeMillis();
        if (lastMetadataLoadAttemptMs < 0
                || now - lastMetadataLoadAttemptMs >= METADATA_RETRY_INTERVAL_MS) {
            synchronized (this) {
                if (videoMetadataJson == null
                        && (lastMetadataLoadAttemptMs < 0
                                || now - lastMetadataLoadAttemptMs >= METADATA_RETRY_INTERVAL_MS)) {
                    lastMetadataLoadAttemptMs = now;
                    loadVideoMetadata();
                }
            }
        }
        return videoMetadataJson;
    }

    @OptIn(markerClass = UnstableApi.class)
    void setHeaders(Map<String, String> httpHeaders) {
        defaultHttpDataSourceFactory.setDefaultRequestProperties(httpHeaders);
    }

    /**
     * Asks again for what {@code isWaitedFor} says the user waits for, while {@code isStarting}
     * says the video cannot start yet. Both are asked on loading threads.
     */
    void hedge(@NonNull BooleanSupplier isStarting, @NonNull BooleanSupplier isWaitedFor) {
        this.isStarting = isStarting;
        this.isWaitedFor = isWaitedFor;
    }

    /** A source on a connection of its own: one from a pool may be as dead as the first. */
    @OptIn(markerClass = UnstableApi.class)
    private HttpDataSource newConnectionDataSource() {
        // Made here, on a loading thread: the first client's setup is not work for the main thread.
        OkHttpClient client =
                new OkHttpClient.Builder()
                        .connectTimeout(SECOND_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        .readTimeout(DefaultHttpDataSource.DEFAULT_READ_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                        .connectionPool(new ConnectionPool(0, 1, TimeUnit.SECONDS))
                        .build();
        return new CustomHttpDataSource(
                new OkHttpDataSource.Factory(client)
                        .setUserAgent("ExoPlayer")
                        .setDefaultRequestProperties(httpHeaders)
                        .createDataSource(),
                loggerOptions);
    }

    /** Whether the cache holds the first byte of {@code dataSpec}. */
    boolean isCached(@NonNull DataSpec dataSpec) {
        return SimpleCacheSingleton.getInstance(context, maxCacheSize, cacheDirectory)
                .simpleCache.isCached(CacheKeyFactory.DEFAULT.buildCacheKey(dataSpec), dataSpec.position, 1);
    }

    @NonNull
    @OptIn(markerClass = UnstableApi.class)
    @Override
    public DataSource createDataSource() {
        DataSource http =
                isStarting == null
                        ? customFactory.createDataSource()
                        : new HedgedDataSource(
                                customFactory::createDataSource,
                                this::newConnectionDataSource,
                                isStarting,
                                isWaitedFor);
        DataSource dataSource = new CountingDataSource(new FirstMebibyteDataSource(http));
        TransferListener transferListener = new CustomTransferListener(
                context, loggerOptions,
                jsonObject -> {
                    videoMetadataJson = jsonObject;
                }
        );

        SimpleCache simpleCache = SimpleCacheSingleton.getInstance(context, maxCacheSize, cacheDirectory).simpleCache;
        CacheDataSource cacheDataSource = new CacheDataSource(simpleCache, dataSource,
                new FileDataSource(), new CacheDataSink(simpleCache, maxFileSize),
                CacheDataSource.FLAG_BLOCK_ON_CACHE | CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR, null);
        // A playlist is a few hundred bytes: asked for again, it comes long before a preload or an
        // abandoned player that holds it in the cache lets go.
        CacheDataSource playlistDataSource = new CacheDataSource(simpleCache, dataSource,
                new FileDataSource(), new CacheDataSink(simpleCache, maxFileSize),
                CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR, null);
        DataSource cache = new PlaylistsUnlockedDataSource(cacheDataSource, playlistDataSource);

        cache.addTransferListener(transferListener);

        // Playlists fetched ahead into memory (PlaylistMemory) are read from there.
        return new PlaylistMemory.ServingDataSource(cache);
    }

    /**
     * Opens playlists with {@code playlists}, which does not wait for the cache, and everything else
     * with {@code others}.
     */
    private static final class PlaylistsUnlockedDataSource implements DataSource {
        private final DataSource others;
        private final DataSource playlists;
        @Nullable private DataSource current;

        PlaylistsUnlockedDataSource(DataSource others, DataSource playlists) {
            this.others = others;
            this.playlists = playlists;
        }

        @Override
        public void addTransferListener(@NonNull TransferListener transferListener) {
            others.addTransferListener(transferListener);
            playlists.addTransferListener(transferListener);
        }

        @Override
        public long open(@NonNull DataSpec dataSpec) throws IOException {
            String file = dataSpec.uri.getLastPathSegment();
            current = file != null && file.endsWith(".m3u8") ? playlists : others;
            return current.open(dataSpec);
        }

        @Override
        public int read(@NonNull byte[] buffer, int offset, int length) throws IOException {
            return current.read(buffer, offset, length);
        }

        @Nullable
        @Override
        public Uri getUri() {
            return current == null ? null : current.getUri();
        }

        @NonNull
        @Override
        public Map<String, List<String>> getResponseHeaders() {
            return current == null ? Collections.emptyMap() : current.getResponseHeaders();
        }

        @Override
        public void close() throws IOException {
            DataSource closing = current;
            current = null;
            if (closing != null) {
                closing.close();
            }
        }
    }
}


