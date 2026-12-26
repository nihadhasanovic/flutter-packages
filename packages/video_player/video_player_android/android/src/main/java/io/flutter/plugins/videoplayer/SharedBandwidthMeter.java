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

  @Nullable private static DefaultBandwidthMeter meter;

  private SharedBandwidthMeter() {}

  @NonNull
  static synchronized DefaultBandwidthMeter get(@NonNull Context context) {
    if (meter == null) {
      meter = builder(context).build();
      Context app = context.getApplicationContext();
      if (app != null) { // Null for a mocked context, in tests.
        meter.addEventListener(new Handler(Looper.getMainLooper()), new WifiSpeedKeeper(app)::keep);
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
