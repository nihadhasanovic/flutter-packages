// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.media3.common.C;
import androidx.media3.common.util.NetworkTypeObserver;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter;

/**
 * The bandwidth meter every player and download shares, in place of Media3's singleton. On Wi-Fi it
 * starts from what an earlier launch measured there: Media3's own start is a guess for the whole
 * country (3.2 Mbit/s), so on a fast network the first video after a launch played its first
 * segment in a lower quality.
 */
@UnstableApi
final class SharedBandwidthMeter {
  @VisibleForTesting static final String PREFERENCES = "video_player_bandwidth";
  @VisibleForTesting static final String WIFI_BPS = "wifi_bps";
  @VisibleForTesting static final long SAVE_INTERVAL_MS = 30_000;

  /** Above Media3's start for Wi-Fi in any country: a slower memory would only lower it. */
  private static final long MIN_START_BPS = 5_000_000;

  /**
   * On a measured network slower than this a video starts in a lower quality, and gets its best one
   * from the second segment on: the first segment of the best one kept the cover up meanwhile.
   */
  @VisibleForTesting static final long SLOW_NETWORK_BPS = 8_000_000;

  /** Share of a slow network's speed a video's first segment may take. */
  private static final double SLOW_START_FRACTION = 0.3;

  @Nullable private static DefaultBandwidthMeter meter;

  /** Whether the meter has measured the network the phone is on: it reports a guess until then. */
  @VisibleForTesting static volatile boolean isMeasured;

  private SharedBandwidthMeter() {}

  @NonNull
  static synchronized DefaultBandwidthMeter get(@NonNull Context context) {
    if (meter == null) {
      meter = builder(context).build();
      Context app = context.getApplicationContext();
      if (app != null) { // Null for a mocked context, in tests.
        Handler mainThread = new Handler(Looper.getMainLooper());
        meter.addEventListener(mainThread, new WifiSpeedKeeper(app)::keep);
        meter.addEventListener(mainThread, new MeasurementCounter(app)::count);
      }
    }
    return meter;
  }

  /** A meter's builder with this start, for one that is asked before the shared one knows. */
  @NonNull
  static DefaultBandwidthMeter.Builder builder(@NonNull Context context) {
    return new DefaultBandwidthMeter.Builder(context)
        .setInitialBitrateSupplier(networkType -> startBitrate(context, networkType));
  }

  /**
   * A quarter of the last speed on Wi-Fi: this one may be another, slower one, and a too large first
   * segment keeps the cover up longer. Below {@link NetworkPriority#FAST_NETWORK_BPS}, whose rules
   * let the neighbours load beside the video on screen: only a measurement turns them on.
   */
  private static long startBitrate(@NonNull Context context, int networkType) {
    Context app = context.getApplicationContext();
    if (networkType != C.NETWORK_TYPE_WIFI || app == null) return C.TIME_UNSET;
    long start =
        app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getLong(WIFI_BPS, 0) / 4;
    return start >= MIN_START_BPS
        ? Math.min(start, NetworkPriority.FAST_NETWORK_BPS - 1)
        : C.TIME_UNSET;
  }

  /** The highest bitrate a video starts with at the meter's estimate {@code estimateBps}. */
  static double startBudgetBps(long estimateBps) {
    boolean isSlow = isMeasured && estimateBps < SLOW_NETWORK_BPS;
    return estimateBps
        * (isSlow ? SLOW_START_FRACTION : ExactHlsSegmentDownloader.BANDWIDTH_FRACTION);
  }

  /**
   * Whether many small files may be asked for at once at the meter's estimate {@code estimateBps}:
   * on a fast network, and on Wi-Fi that was not slow last time until this one is measured. A
   * launch whose first videos are in the cache measures none before the first video of a profile's
   * grid is opened.
   */
  static boolean takesManySmallFiles(long estimateBps) {
    return estimateBps >= (isMeasured ? NetworkPriority.FAST_NETWORK_BPS : MIN_START_BPS);
  }

  /** Tells {@link #isMeasured} from the samples since the type of network changed. */
  @VisibleForTesting
  static final class MeasurementCounter {
    // Media3's meter reports a measured speed from one of these on.
    @VisibleForTesting static final long MEASURED_BYTES = 512 * 1024;
    private static final long MEASURED_MS = 2_000;

    private final Context app;
    private int networkType = C.NETWORK_TYPE_UNKNOWN;
    private int samples;
    private long bytes;
    private long loadingMs;

    MeasurementCounter(@NonNull Context app) {
      this.app = app;
    }

    void count(int elapsedMs, long bytesTransferred, long bitrateEstimate) {
      int type = NetworkTypeObserver.getInstance(app).getNetworkType();
      if (type != networkType) {
        // The meter tells its guess for the new type at once.
        networkType = type;
        samples = 0;
        bytes = 0;
        loadingMs = 0;
        isMeasured = false;
        return;
      }
      samples++;
      bytes += bytesTransferred;
      loadingMs += elapsedMs;
      isMeasured = samples >= 2 && (bytes >= MEASURED_BYTES || loadingMs >= MEASURED_MS);
    }
  }

  /** Keeps the speed on Wi-Fi for the next launch, now and then. */
  @VisibleForTesting
  static final class WifiSpeedKeeper {
    private final Context app;

    // Not at once: the first measurements are of a few small files.
    private long keptAtMs = SystemClock.elapsedRealtime();

    WifiSpeedKeeper(@NonNull Context app) {
      this.app = app;
    }

    void keep(int elapsedMs, long bytesTransferred, long bitrateEstimate) {
      long nowMs = SystemClock.elapsedRealtime();
      if (nowMs - keptAtMs < SAVE_INTERVAL_MS
          || NetworkTypeObserver.getInstance(app).getNetworkType() != C.NETWORK_TYPE_WIFI
          // Not measured yet: the meter reports the start it was given.
          || bitrateEstimate == startBitrate(app, C.NETWORK_TYPE_WIFI)) {
        return;
      }
      keptAtMs = nowMs;
      SharedPreferences preferences = app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
      preferences.edit().putLong(WIFI_BPS, bitrateEstimate).apply();
    }
  }
}
