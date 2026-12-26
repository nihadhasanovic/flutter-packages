// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public final class LaunchPreloadTest {
  @Rule public final TemporaryFolder folder = new TemporaryFolder();

  private File write(String contents) throws IOException {
    File file = new File(folder.getRoot(), LaunchPreload.FILE_NAME);
    try (FileOutputStream out = new FileOutputStream(file)) {
      out.write(contents.getBytes(StandardCharsets.UTF_8));
    }
    return file;
  }

  private static String saved(String url, String cacheDirectory, Object maxCacheBytes) {
    return "{\"url\": \""
        + url
        + "\", \"cacheDirectory\": \""
        + cacheDirectory
        + "\", \"maxCacheBytes\": "
        + maxCacheBytes
        + "}";
  }

  @Test
  public void readsTheSavedVideo() throws IOException {
    File file = write(saved("https://cdn.test/reels/clip.m3u8", "streaming", 524288000));

    LaunchPreload preload = LaunchPreload.read(file, file.lastModified());

    assertNotNull(preload);
    assertEquals("https://cdn.test/reels/clip.m3u8", preload.uri);
    assertEquals("streaming", preload.cacheDirectory);
    assertEquals(524288000L, preload.maxCacheBytes);
  }

  @Test
  public void readsNothingWithoutAFile() {
    assertNull(LaunchPreload.read(new File(folder.getRoot(), "none.json"), 0));
  }

  @Test
  public void readsNothingSavedTooLongAgo() throws IOException {
    File file = write(saved("https://cdn.test/reels/clip.m3u8", "streaming", 100));

    assertNotNull(LaunchPreload.read(file, file.lastModified() + LaunchPreload.MAX_AGE_MS));
    assertNull(LaunchPreload.read(file, file.lastModified() + LaunchPreload.MAX_AGE_MS + 1));
  }

  @Test
  public void readsNothingFromADamagedFile() throws IOException {
    String[] damaged = {
      "",
      "not json",
      "[]",
      "{\"url\": \"https://cdn.test/reels/clip.m3u8\"}",
      saved("file:///data/clip.m3u8", "streaming", 100),
      saved("https://cdn.test/photo.jpg", "streaming", 100),
      saved("https:///clip.m3u8", "streaming", 100),
      saved("processing", "streaming", 100),
      saved("https://cdn.test/reels/clip.m3u8", "", 100),
      saved("https://cdn.test/reels/clip.m3u8", "..", 100),
      saved("https://cdn.test/reels/clip.m3u8", "a/b", 100),
      saved("https://cdn.test/reels/clip.m3u8", "streaming", 0),
      saved("https://cdn.test/reels/clip.m3u8", "streaming", -1),
      saved("https://cdn.test/reels/clip.m3u8", "streaming", "\"lots\""),
    };
    for (String contents : damaged) {
      File file = write(contents);
      assertNull(contents, LaunchPreload.read(file, file.lastModified()));
    }
  }

  @Test
  public void readsNothingFromAnOversizedFile() throws IOException {
    StringBuilder padding = new StringBuilder();
    for (int i = 0; i < 20000; i++) {
      padding.append(' ');
    }
    File file = write(saved("https://cdn.test/reels/clip.m3u8", "streaming", 100) + padding);

    assertTrue(file.length() > 16 * 1024);
    assertNull(LaunchPreload.read(file, file.lastModified()));
  }
}
