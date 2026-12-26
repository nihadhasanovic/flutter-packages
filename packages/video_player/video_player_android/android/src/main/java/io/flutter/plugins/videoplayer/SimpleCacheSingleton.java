package io.flutter.plugins.videoplayer;
import android.content.Context;

import androidx.annotation.VisibleForTesting;
import androidx.media3.common.util.Log;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.database.StandaloneDatabaseProvider;

import java.io.File;

@UnstableApi
public class SimpleCacheSingleton {
    LeastRecentlyUsedCacheEvictor evictor;
    SimpleCache simpleCache;

    private static volatile SimpleCacheSingleton instance;

    private SimpleCacheSingleton(Context context, long maxCacheSize, String cacheDirectory) {
        evictor = new LeastRecentlyUsedCacheEvictor(maxCacheSize);
        File cacheFile = new File(context.getCacheDir(), cacheDirectory);
        Log.d("Cache", "file + " + cacheFile.getPath());
        touchMarker(cacheFile);
        simpleCache = new SimpleCache(cacheFile, evictor, new StandaloneDatabaseProvider(context));
    }

    /**
     * Makes the cache's marker (its .uid file) look new. Written once, it was the oldest file of the
     * cache, the first Android deletes to free storage; without it the next launch drops every video.
     */
    @VisibleForTesting
    static void touchMarker(File cacheDirectory) {
        File[] markers = cacheDirectory.listFiles((directory, name) -> name.endsWith(".uid"));
        if (markers == null) return;
        for (File marker : markers) {
            marker.setLastModified(System.currentTimeMillis());
        }
    }

    public synchronized static SimpleCacheSingleton getInstance(Context context, long maxCacheSize, String cacheDirectory) {
        if (instance == null) {
            synchronized (SimpleCacheSingleton.class) {
                if (instance == null)
                    instance = new SimpleCacheSingleton(context, maxCacheSize, cacheDirectory);
            }
        }
        return instance;
    }
}