// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.*;

import android.media.ImageReader;
import io.flutter.view.TextureRegistry;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.MockitoJUnit;
import org.mockito.junit.MockitoRule;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public final class VideoSurfaceProducersTest {
  @Mock private TextureRegistry mockRegistry;
  @Mock private TextureRegistry.SurfaceProducer mockFlutterProducer;
  @Mock private TextureRegistry.ImageTextureEntry mockEntry;

  @Rule public MockitoRule initRule = MockitoJUnit.rule();

  @Test
  public void gateIsOnlyTrueForMediaTekWithMaliFromApi31() {
    assertTrue(VideoSurfaceProducers.isMediaTekMali(31, "Mediatek", true));
    assertTrue(VideoSurfaceProducers.isMediaTekMali(35, "MediaTek", true));

    assertFalse(VideoSurfaceProducers.isMediaTekMali(30, "Mediatek", true));
    assertFalse(VideoSurfaceProducers.isMediaTekMali(34, "Mediatek", false));
    assertFalse(VideoSurfaceProducers.isMediaTekMali(34, "QTI", true));
    assertFalse(VideoSurfaceProducers.isMediaTekMali(34, "Samsung", true));
    assertFalse(VideoSurfaceProducers.isMediaTekMali(34, null, true));
  }

  @Test
  public void createsTheCpuReadableProducer() {
    when(mockRegistry.createImageTexture()).thenReturn(mockEntry);
    try (MockedStatic<CpuReadableSurfaceProducer> mockedProducer =
        mockStatic(CpuReadableSurfaceProducer.class)) {
      mockedProducer
          .when(CpuReadableSurfaceProducer::createImageReader)
          .thenReturn(mock(ImageReader.class));

      TextureRegistry.SurfaceProducer producer =
          VideoSurfaceProducers.createCpuReadable(mockRegistry);

      assertTrue(producer instanceof CpuReadableSurfaceProducer);
      verify(mockRegistry, never()).createSurfaceProducer();
    }
  }

  @Test
  public void fallsBackToFlutterProducerAndReleasesTheEntryWhenTheReaderFails() {
    when(mockRegistry.createImageTexture()).thenReturn(mockEntry);
    when(mockRegistry.createSurfaceProducer()).thenReturn(mockFlutterProducer);
    try (MockedStatic<CpuReadableSurfaceProducer> mockedProducer =
        mockStatic(CpuReadableSurfaceProducer.class)) {
      mockedProducer
          .when(CpuReadableSurfaceProducer::createImageReader)
          .thenThrow(new IllegalArgumentException("usage not supported"));

      TextureRegistry.SurfaceProducer producer =
          VideoSurfaceProducers.createCpuReadable(mockRegistry);

      assertSame(mockFlutterProducer, producer);
      verify(mockEntry).release();
    }
  }

  @Test
  public void fallsBackToFlutterProducerWhenTheEntryFails() {
    when(mockRegistry.createImageTexture()).thenThrow(new IllegalStateException("no engine"));
    when(mockRegistry.createSurfaceProducer()).thenReturn(mockFlutterProducer);

    assertSame(mockFlutterProducer, VideoSurfaceProducers.createCpuReadable(mockRegistry));
  }
}
