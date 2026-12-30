// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.media.MediaCrypto;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Looper;
import android.view.Surface;
import androidx.media3.common.MimeTypes;
import androidx.media3.test.utils.robolectric.ShadowMediaCodecConfig;
import io.flutter.view.TextureRegistry;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowMediaCodec;

/** A real player, with decoders that stand in for the phone's. */
@RunWith(RobolectricTestRunner.class)
public class LastVideoFailsTest {
  @Rule
  public ShadowMediaCodecConfig codecs = ShadowMediaCodecConfig.withAllDefaultSupportedCodecs();

  private static void until(BooleanSupplier done) throws InterruptedException {
    final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!done.getAsBoolean() && System.nanoTime() < end) {
      Thread.sleep(5);
      Shadows.shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.MILLISECONDS);
    }
  }

  @Test
  public void theNextVideoLoadsThoughTheLastOneFailedAsThePlayerGotIt() throws Exception {
    final AtomicBoolean isFirst = new AtomicBoolean(true);
    final AtomicBoolean isInSetup = new AtomicBoolean();
    final AtomicBoolean hasFailed = new AtomicBoolean();
    ShadowMediaCodec.addDecoder(
        "media3.video.avc",
        new ShadowMediaCodec.CodecConfig(
            100_000,
            100_000,
            new ShadowMediaCodec.CodecConfig.Codec() {
              @Override
              public void process(ByteBuffer in, ByteBuffer out) {
                out.put(in);
              }

              @Override
              public void onConfigured(
                  MediaFormat format, Surface surface, MediaCrypto crypto, int flags) {
                if (!MimeTypes.VIDEO_H264.equals(format.getString(MediaFormat.KEY_MIME))
                    || !isFirst.getAndSet(false)) {
                  return;
                }
                isInSetup.set(true);
                // The main thread gives the player its next video meanwhile.
                try {
                  Thread.sleep(200);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
                hasFailed.set(true);
                throw new IllegalStateException("no decoder free");
              }
            }));
    Context context = RuntimeEnvironment.getApplication();
    TextureRegistry.SurfaceProducer producer = mock(TextureRegistry.SurfaceProducer.class);
    when(producer.getSurface()).thenReturn(new Surface(new SurfaceTexture(1)));
    when(producer.getForcedNewSurface()).thenReturn(new Surface(new SurfaceTexture(2)));
    FeedPlayerPool.Options options = new FeedPlayerPool.Options();
    options.cacheDirectory = "streaming";
    options.bufferOptions =
        new VideoPlayerBufferOptions(
            1000L, 1000L, 100L, 100L, 1000L, 1000L, 1000L, 1279, 719, 0.85, 0.75, null, null);
    List<Object> ready = new ArrayList<>();
    PooledPlayer player =
        new PooledPlayer(
            0,
            context,
            producer,
            options,
            new AudioOutputWarmer(context, () -> false),
            event -> {
              if ("ready".equals(event.get("type"))) ready.add(event.get("generation"));
            });
    String clip =
        new Uri.Builder()
            .scheme("android.resource")
            .authority(context.getPackageName())
            .appendPath(Integer.toString(R.raw.black_with_silence))
            .build()
            .toString();
    try {
      player.prepare(clip, 1, options.bufferOptions, true, null);
      until(isInSetup::get);
      // As the feed gives a player on: its video leaves the window, then it gets the next one.
      player.park();
      player.prepare(clip, 2, options.bufferOptions, true, null);
      until(() -> ready.contains(2L));

      assertTrue("the last video's decoder failed", hasFailed.get());
      assertTrue("the next video is ready", ready.contains(2L));
    } finally {
      player.release();
    }
  }
}
