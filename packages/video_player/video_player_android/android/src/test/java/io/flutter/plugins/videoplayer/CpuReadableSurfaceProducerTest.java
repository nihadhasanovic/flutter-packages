// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.robolectric.Shadows.shadowOf;

import android.graphics.ImageFormat;
import android.hardware.HardwareBuffer;
import android.media.Image;
import android.media.ImageReader;
import android.os.Looper;
import io.flutter.view.TextureRegistry;
import java.time.Duration;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnit;
import org.mockito.junit.MockitoRule;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowChoreographer;

@RunWith(RobolectricTestRunner.class)
public final class CpuReadableSurfaceProducerTest {
  @Mock private TextureRegistry.ImageTextureEntry mockEntry;
  @Mock private ImageReader mockReader;

  @Rule public MockitoRule initRule = MockitoJUnit.rule();

  private CpuReadableSurfaceProducer producer;
  private ImageReader.OnImageAvailableListener imageListener;

  @Before
  public void setUp() {
    producer = new CpuReadableSurfaceProducer(mockEntry, mockReader);
    ArgumentCaptor<ImageReader.OnImageAvailableListener> listenerCaptor =
        ArgumentCaptor.forClass(ImageReader.OnImageAvailableListener.class);
    verify(mockReader).setOnImageAvailableListener(listenerCaptor.capture(), any());
    imageListener = listenerCaptor.getValue();
  }

  private Image deliverImage() {
    Image image = mock(Image.class);
    when(mockReader.acquireLatestImage()).thenReturn(image);
    imageListener.onImageAvailable(mockReader);
    return image;
  }

  /** Runs the next vsyncs and the delay Flutter gets to take a pushed image. */
  private static void letFlutterTakeThePushedImage() {
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50));
  }

  @Test
  public void pushesEachImageAndKeepsOnlyTheNewestFourOpen() {
    Image[] images = new Image[6];
    for (int i = 0; i < images.length; i++) {
      images[i] = deliverImage();
      verify(mockEntry).pushImage(images[i]);
      letFlutterTakeThePushedImage();
    }

    verify(images[0]).close();
    verify(images[1]).close();
    verify(images[2], never()).close();
    verify(images[3], never()).close();
    verify(images[4], never()).close();
    verify(images[5], never()).close();
  }

  // The simulated frames of Android 37, which this package compiles against, don't keep the delay.
  @Test
  @Config(sdk = 34)
  public void pushesTheNextImageOnlyAfterTheNextFrameAndTheTimeFlutterGetsToTakeThePushedOne() {
    Duration defaultFrameDelay = ShadowChoreographer.getFrameDelay();
    ShadowChoreographer.setFrameDelay(Duration.ofMillis(16));
    try {
      deliverImage();
      Image second = deliverImage();

      // The next frame comes after 16 ms, and Flutter gets 6 ms more to take the pushed image.
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20));
      verify(mockEntry, never()).pushImage(second);

      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5));
      verify(mockEntry).pushImage(second);
    } finally {
      ShadowChoreographer.setFrameDelay(defaultFrameDelay);
    }
  }

  @Test
  @Config(sdk = 34)
  public void readerAsksForCpuReadableBuffers() {
    ImageReader reader = CpuReadableSurfaceProducer.createImageReader();
    try {
      // Without USAGE_CPU_READ_OFTEN the decoder's buffers show the staircase on MediaTek Mali.
      assertEquals(
          HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | HardwareBuffer.USAGE_CPU_READ_OFTEN,
          reader.getUsage());
      assertEquals(ImageFormat.PRIVATE, reader.getImageFormat());
    } finally {
      reader.close();
    }
  }

  @Test
  public void holdsAnImageBackUntilFlutterHadTimeToTakeThePushedOne() {
    Image first = deliverImage();
    Image second = deliverImage();

    verify(mockEntry).pushImage(first);
    verify(mockEntry, never()).pushImage(second);

    letFlutterTakeThePushedImage();

    verify(mockEntry).pushImage(second);
    verify(first, never()).close();
  }

  @Test
  public void skipsTheOldestWhenMoreThanTwoImagesWait() {
    Image first = deliverImage();
    Image skipped = deliverImage();
    Image third = deliverImage();
    Image fourth = deliverImage();

    letFlutterTakeThePushedImage();
    letFlutterTakeThePushedImage();

    verify(mockEntry).pushImage(first);
    verify(skipped).close();
    verify(mockEntry, never()).pushImage(skipped);
    verify(mockEntry).pushImage(third);
    verify(mockEntry).pushImage(fourth);
  }

  @Test
  public void releaseClosesEverythingOnceAndCanRunTwice() {
    Image pushed = deliverImage();
    Image waiting = deliverImage();

    producer.release();
    assertTrue(shadowOf(Looper.getMainLooper()).isIdle());
    producer.release();
    letFlutterTakeThePushedImage();

    verify(mockReader).setOnImageAvailableListener(null, null);
    verify(mockEntry, times(1)).release();
    verify(pushed, times(1)).close();
    verify(waiting, times(1)).close();
    verify(mockEntry, never()).pushImage(waiting);
    verify(mockReader, times(1)).close();
  }

  @Test
  public void imageArrivingAfterReleaseIsClosedAndNotPushed() {
    producer.release();

    Image late = deliverImage();

    verify(late).close();
    verify(mockEntry, never()).pushImage(any());
  }
}
