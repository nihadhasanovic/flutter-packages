// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.media.ImageReader;
import android.os.Build;
import android.util.Log;
import androidx.annotation.ChecksSdkIntAtLeast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import io.flutter.view.TextureRegistry;
import java.io.File;

/** Creates the surface producer a texture video player renders into. */
final class VideoSurfaceProducers {
  private static final String TAG = "VideoSurfaceProducers";

  private VideoSurfaceProducers() {}

  /**
   * Returns a {@link CpuReadableSurfaceProducer} on MediaTek phones with a Mali GPU, otherwise
   * Flutter's own producer.
   */
  @NonNull
  static TextureRegistry.SurfaceProducer create(@NonNull TextureRegistry registry) {
    if (!isMediaTekMali()) {
      return registry.createSurfaceProducer();
    }
    return createCpuReadable(registry);
  }

  /**
   * Falls back to Flutter's own producer if the CPU-readable one cannot be created. This only
   * covers creation: the decoder allocates the buffers later, and a failure there is not caught
   * here.
   */
  @RequiresApi(Build.VERSION_CODES.Q)
  @VisibleForTesting
  @NonNull
  static TextureRegistry.SurfaceProducer createCpuReadable(@NonNull TextureRegistry registry) {
    TextureRegistry.ImageTextureEntry entry = null;
    ImageReader reader = null;
    try {
      entry = registry.createImageTexture();
      reader = CpuReadableSurfaceProducer.createImageReader();
      return new CpuReadableSurfaceProducer(entry, reader);
    } catch (RuntimeException e) {
      if (reader != null) {
        reader.close();
      }
      if (entry != null) {
        entry.release();
      }
      Log.w(TAG, "Using Flutter's surface producer: the CPU-readable one failed", e);
      return registry.createSurfaceProducer();
    }
  }

  /**
   * Whether this phone needs {@link CpuReadableSurfaceProducer}: Impeller Vulkan shows videos as
   * shifted blocks with green bands on MediaTek + Mali-G610-class GPUs
   * (https://github.com/flutter/flutter/issues/193551). Remove this when Flutter fixes it.
   *
   * <p>It ignores which renderer is active, because the plugin cannot see Impeller's backend: Flutter
   * 3.47 keeps MediaTek phones below vendor SDK 32 on OpenGLES, and flutter/flutter#197327 lowers
   * that to 31, so a Flutter upgrade puts more of these phones on Vulkan. The producer is correct on
   * both backends.
   *
   * <p>It is deliberately wider than the bug: phones with older Mali GPUs (G52, G57, G68) are not
   * affected but get the producer too, so affected GPUs nobody has tested yet are covered. On slow
   * GPUs it can cost some frames, mostly with 60 fps video.
   */
  @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.S)
  static boolean isMediaTekMali() {
    return DeviceGate.IS_MEDIATEK_MALI;
  }

  @VisibleForTesting
  static boolean isMediaTekMali(int sdkInt, @Nullable String socManufacturer, boolean hasMaliDriver) {
    // Build.SOC_MANUFACTURER needs API 31; Flutter never picks Vulkan on MediaTek below it.
    return sdkInt >= Build.VERSION_CODES.S
        && "Mediatek".equalsIgnoreCase(socManufacturer)
        && hasMaliDriver;
  }

  // Computed once, on first use: the answer cannot change while the process runs.
  private static final class DeviceGate {
    static final boolean IS_MEDIATEK_MALI = compute();

    private static boolean compute() {
      String socManufacturer =
          Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? Build.SOC_MANUFACTURER : null;
      boolean hasMaliDriver = hasMaliDriver();
      boolean result = isMediaTekMali(Build.VERSION.SDK_INT, socManufacturer, hasMaliDriver);
      if (Log.isLoggable(TAG, Log.INFO)) {
        Log.i(
            TAG,
            "SoC "
                + socManufacturer
                + ", Mali driver "
                + hasMaliDriver
                + ": "
                + (result ? "CPU-readable" : "Flutter's")
                + " video surface producer");
      }
      return result;
    }

    // Mali's GLES driver file: a cheap check that needs no GL context and no process.
    private static boolean hasMaliDriver() {
      return new File("/vendor/lib64/egl/libGLES_mali.so").exists()
          || new File("/vendor/lib/egl/libGLES_mali.so").exists();
    }
  }
}
