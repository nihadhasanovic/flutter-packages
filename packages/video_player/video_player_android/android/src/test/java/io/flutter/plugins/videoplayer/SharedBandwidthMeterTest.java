// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Looper;
import androidx.media3.common.C;
import androidx.media3.common.util.NetworkTypeObserver;
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter;
import java.time.Duration;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadows.ShadowNetworkInfo;
import org.robolectric.shadows.ShadowSystemClock;

@RunWith(RobolectricTestRunner.class)
@SuppressWarnings("deprecation") // The network types Media3 reads.
public final class SharedBandwidthMeterTest {
  private final Context context = RuntimeEnvironment.getApplication();
  private SharedPreferences preferences;

  @Before
  public void setUp() {
    preferences =
        context.getSharedPreferences(SharedBandwidthMeter.PREFERENCES, Context.MODE_PRIVATE);
    preferences.edit().clear().commit();
    NetworkTypeObserver.resetForTests();
  }

  private static long startOn(int networkType, DefaultBandwidthMeter.Builder builder) {
    DefaultBandwidthMeter meter = builder.build();
    meter.setNetworkTypeOverride(networkType);
    return meter.getBitrateEstimate();
  }

  private long startOn(int networkType) {
    return startOn(networkType, SharedBandwidthMeter.builder(context));
  }

  private long media3StartOn(int networkType) {
    return startOn(networkType, new DefaultBandwidthMeter.Builder(context));
  }

  private void keep(long bitsPerSecond) {
    preferences.edit().putLong(SharedBandwidthMeter.WIFI_BPS, bitsPerSecond).commit();
  }

  @Test
  public void aMeterStartsFromAQuarterOfTheLastWifiSpeed_onWifiOnly() {
    keep(40_000_000);

    assertEquals(10_000_000, startOn(C.NETWORK_TYPE_WIFI));
    assertEquals(media3StartOn(C.NETWORK_TYPE_4G), startOn(C.NETWORK_TYPE_4G));
  }

  // This Wi-Fi may be a slow one, where the neighbours' loads hold back the video on screen.
  @Test
  public void aFastLastSpeed_doesNotCountAsAFastNetworkYet() {
    keep(300_000_000);

    assertEquals(NetworkPriority.FAST_NETWORK_BPS - 1, startOn(C.NETWORK_TYPE_WIFI));
  }

  @Test
  public void aSlowOrUnknownLastSpeed_leavesMedia3sStart() {
    assertEquals(media3StartOn(C.NETWORK_TYPE_WIFI), startOn(C.NETWORK_TYPE_WIFI));
    keep(8_000_000);
    assertEquals(media3StartOn(C.NETWORK_TYPE_WIFI), startOn(C.NETWORK_TYPE_WIFI));
  }

  // Early on the meter reports its own start: kept, each launch would start from a quarter of it.
  @Test
  public void theSpeedIsKept_onlyOnceMeasuredForAWhile() throws InterruptedException {
    connect(ConnectivityManager.TYPE_WIFI);
    keep(40_000_000);
    SharedBandwidthMeter.WifiSpeedKeeper keeper = new SharedBandwidthMeter.WifiSpeedKeeper(context);

    keeper.keep(0, 0, 10_000_000);
    assertEquals(40_000_000, keptSpeed());

    ShadowSystemClock.advanceBy(Duration.ofMillis(SharedBandwidthMeter.SAVE_INTERVAL_MS));
    // Nothing was loaded meanwhile: still the start.
    keeper.keep(50, 1_000, 10_000_000);
    assertEquals(40_000_000, keptSpeed());

    keeper.keep(50, 1_000_000, 80_000_000);
    keeper.keep(50, 1_000_000, 60_000_000);
    assertEquals(80_000_000, keptSpeed());
  }

  @Test
  public void aSpeedOnMobileData_isNotKept() throws InterruptedException {
    connect(ConnectivityManager.TYPE_MOBILE);
    keep(100_000_000);
    SharedBandwidthMeter.WifiSpeedKeeper keeper = new SharedBandwidthMeter.WifiSpeedKeeper(context);

    ShadowSystemClock.advanceBy(Duration.ofMillis(SharedBandwidthMeter.SAVE_INTERVAL_MS));
    keeper.keep(50, 1_000_000, 6_000_000);

    assertEquals(100_000_000, keptSpeed());
  }

  // The launch asks for its download's quality before the shared meter knows the network.
  @Test
  public void aDownloadThatStartsBeforeTheNetworkIsKnown_countsOnItToo() throws InterruptedException {
    connect(ConnectivityManager.TYPE_WIFI);
    NetworkTypeObserver.resetForTests();
    keep(40_000_000);

    assertEquals(10_000_000, ExactHlsSegmentDownloader.bitrateEstimate(context));
  }

  private long keptSpeed() {
    return preferences.getLong(SharedBandwidthMeter.WIFI_BPS, 0);
  }

  private void connect(int type) throws InterruptedException {
    ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
    shadowOf(manager)
        .setActiveNetworkInfo(
            ShadowNetworkInfo.newInstance(
                NetworkInfo.DetailedState.CONNECTED, type, 0, true, NetworkInfo.State.CONNECTED));
    // It starts to listen on a thread of its own.
    NetworkTypeObserver observer = NetworkTypeObserver.getInstance(context);
    for (int i = 0; i < 200 && observer.getNetworkType() == C.NETWORK_TYPE_UNKNOWN; i++) {
      Thread.sleep(10);
      context.sendBroadcast(new Intent(ConnectivityManager.CONNECTIVITY_ACTION));
      shadowOf(Looper.getMainLooper()).idle();
    }
    assertNotEquals(C.NETWORK_TYPE_UNKNOWN, observer.getNetworkType());
  }
}
