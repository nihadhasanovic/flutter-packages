// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SimpleCacheSingletonTest {
  private static final long LONG_AGO_MS = 1_600_000_000_000L;

  @Rule public final TemporaryFolder cache = new TemporaryFolder();

  @Test
  public void theMarkerIsNotTheOldestFile() throws Exception {
    File marker = cache.newFile("1a2b3c.uid");
    File video = cache.newFile("0.0.1600000000000.v3.exo");
    assertTrue(marker.setLastModified(LONG_AGO_MS));
    assertTrue(video.setLastModified(LONG_AGO_MS));

    SimpleCacheSingleton.touchMarker(cache.getRoot());

    assertTrue(marker.lastModified() > LONG_AGO_MS);
    assertEquals(LONG_AGO_MS, video.lastModified());
  }

  @Test
  public void aFirstLaunchHasNoMarker() {
    SimpleCacheSingleton.touchMarker(new File(cache.getRoot(), "missing"));
  }
}
