// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.graphics.ImageFormat;
import android.hardware.HardwareBuffer;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Choreographer;
import android.view.Surface;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import io.flutter.view.TextureRegistry;
import java.util.ArrayDeque;

/**
 * A video {@link TextureRegistry.SurfaceProducer} backed by an {@link ImageReader} whose buffers
 * are allocated CPU-readable.
 *
 * <p>On MediaTek phones with a Mali-G610-class GPU, Impeller's Vulkan import of Flutter's own video
 * buffers ({@code PRIVATE}, GPU-only usage) uses the wrong row pitch: videos whose width rounds up
 * to an odd number of 16-pixel tiles show shifted blocks and green bands
 * (https://github.com/flutter/flutter/issues/193551). With {@link
 * HardwareBuffer#USAGE_CPU_READ_OFTEN} the decoder allocates buffers the driver reads correctly.
 *
 * <p>Frames reach Flutter through an {@link TextureRegistry.ImageTextureEntry}. Flutter never closes
 * the images it takes from that entry, so this class closes them, keeping the newest few open like
 * Flutter's own ImageReader producer does.
 *
 * <p>The entry holds one image: a second push before Flutter's raster thread takes the first
 * replaces it, and that frame is lost. Frames that arrive before Flutter had time to take the last
 * push wait here, at most two like in Flutter's producer, and go out one per Flutter frame.
 */
final class CpuReadableSurfaceProducer implements TextureRegistry.SurfaceProducer {
  private static final String TAG = "CpuReadableProducer";
  // Flutter's ImageReader producer allows 5 + 2 images.
  private static final int MAX_IMAGES = 7;
  // One more than the three Flutter's producer keeps, because pushes the entry dropped count too,
  // and closing an image the GPU still reads lets the decoder overwrite it. 4 kept + 2 waiting + 1
  // being acquired fit in MAX_IMAGES.
  private static final int KEPT_IMAGES = 4;
  // Older waiting frames are skipped, as in Flutter's producer.
  private static final int MAX_WAITING_IMAGES = 2;
  // After the vsync of the frame that draws a pushed image, how long Flutter's raster thread gets to
  // take it before the next push.
  private static final long IMAGE_TAKEN_DELAY_MS = 6;

  @NonNull private final TextureRegistry.ImageTextureEntry entry;
  @NonNull private final ImageReader reader;
  private final Handler mainHandler = new Handler(Looper.getMainLooper());
  // Images not pushed yet, oldest first.
  private final ArrayDeque<Image> waitingImages = new ArrayDeque<>();
  // Pushed images not yet closed, oldest first.
  private final ArrayDeque<Image> openImages = new ArrayDeque<>();
  // True from a push until Flutter has had time to take the pushed image.
  private boolean isPushedImagePending = false;
  private boolean released = false;

  private final Runnable onPushedImageTaken =
      () -> {
        isPushedImagePending = false;
        pushOldestWaitingImage();
      };
  private final Choreographer.FrameCallback onFlutterFrameStarted =
      frameTimeNanos -> mainHandler.postDelayed(onPushedImageTaken, IMAGE_TAKEN_DELAY_MS);
  // Posted after the push, so its frame callback usually runs in the vsync that draws the pushed
  // image. Not guaranteed: the engine requests its frames through the native Choreographer.
  private final Runnable waitForFlutterFrame =
      () -> Choreographer.getInstance().postFrameCallback(onFlutterFrameStarted);

  /** Creates the reader; the decoder sets its buffer size, as with Flutter's 1x1 start. */
  @RequiresApi(Build.VERSION_CODES.Q)
  @NonNull
  static ImageReader createImageReader() {
    // USAGE_CPU_READ_OFTEN is what fixes the layout; USAGE_CPU_READ_RARELY does not.
    return ImageReader.newInstance(
        1,
        1,
        ImageFormat.PRIVATE,
        MAX_IMAGES,
        HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | HardwareBuffer.USAGE_CPU_READ_OFTEN);
  }

  CpuReadableSurfaceProducer(
      @NonNull TextureRegistry.ImageTextureEntry entry, @NonNull ImageReader reader) {
    this.entry = entry;
    this.reader = reader;
    // The main looper, because pushImage schedules an engine frame, which needs the main thread.
    reader.setOnImageAvailableListener(this::onImageAvailable, mainHandler);
  }

  private void onImageAvailable(@NonNull ImageReader imageReader) {
    Image image;
    try {
      image = imageReader.acquireLatestImage();
    } catch (IllegalStateException e) {
      // All images are in use; the next callback picks up the newest frame.
      Log.w(TAG, "acquireLatestImage failed", e);
      return;
    }
    if (image == null) {
      return;
    }
    if (released) {
      image.close();
      return;
    }
    waitingImages.addLast(image);
    while (waitingImages.size() > MAX_WAITING_IMAGES) {
      waitingImages.removeFirst().close();
    }
    if (!isPushedImagePending) {
      pushOldestWaitingImage();
    }
  }

  private void pushOldestWaitingImage() {
    Image image = waitingImages.pollFirst();
    if (image == null) {
      return;
    }
    entry.pushImage(image);
    isPushedImagePending = true;
    mainHandler.post(waitForFlutterFrame);
    openImages.addLast(image);
    while (openImages.size() > KEPT_IMAGES) {
      // A no-op when the entry already closed it as a dropped frame.
      openImages.removeFirst().close();
    }
  }

  @Override
  public long id() {
    return entry.id();
  }

  @Override
  public void release() {
    if (released) {
      return;
    }
    released = true;
    reader.setOnImageAvailableListener(null, null);
    mainHandler.removeCallbacks(waitForFlutterFrame);
    mainHandler.removeCallbacks(onPushedImageTaken);
    Choreographer.getInstance().removeFrameCallback(onFlutterFrameStarted);
    // Unregisters the texture and closes the image Flutter has not taken yet.
    entry.release();
    while (!waitingImages.isEmpty()) {
      waitingImages.removeFirst().close();
    }
    while (!openImages.isEmpty()) {
      openImages.removeFirst().close();
    }
    reader.close();
  }

  // A no-op: the plugin never calls it, and a PRIVATE reader takes the size the decoder writes.
  @Override
  public void setSize(int width, int height) {}

  // The reader's creation size (1x1), not the video size. The plugin never calls this or getHeight.
  @Override
  public int getWidth() {
    return reader.getWidth();
  }

  @Override
  public int getHeight() {
    return reader.getHeight();
  }

  @NonNull
  @Override
  public Surface getSurface() {
    return reader.getSurface();
  }

  // The same surface, not a new one as the interface describes: this producer never loses its
  // surface, and the plugin never calls this.
  @NonNull
  @Override
  public Surface getForcedNewSurface() {
    return reader.getSurface();
  }

  // A no-op: a manual-lifecycle producer never resets its surface, so it never calls back.
  @Override
  public void setCallback(@Nullable Callback callback) {}

  // A no-op: every pushed image schedules its own frame.
  @Override
  public void scheduleFrame() {}

  // Same as Flutter's ImageReader producer, so the player applies the rotation itself.
  @Override
  public boolean handlesCropAndRotation() {
    return false;
  }
}
