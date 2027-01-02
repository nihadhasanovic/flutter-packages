// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.database.DatabaseUtils;
import androidx.media3.common.util.Util;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.cache.SimpleCache;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

/** The video cache's index after its folder was cleared, whole or in part. */
@RunWith(RobolectricTestRunner.class)
public class CacheIndexCleanupTest {
  private static final String KEY = "https://example.com/clip_720_00001.ts";

  private final Application context = RuntimeEnvironment.getApplication();
  private final File folder = new File(context.getCacheDir(), "cleanup_test");
  private Field instance;
  private Object otherTestsInstance;
  private SimpleCache cache;

  @Before
  public void setUp() throws Exception {
    instance = SimpleCacheSingleton.class.getDeclaredField("instance");
    instance.setAccessible(true);
    otherTestsInstance = instance.get(null);
  }

  @After
  public void tearDown() throws Exception {
    folder.setReadable(true);
    if (cache != null) cache.release();
    instance.set(null, otherTestsInstance);
  }

  /** The app's cache at its next launch. */
  private SimpleCache launch() throws Exception {
    if (cache != null) cache.release();
    instance.set(null, null);
    cache = SimpleCacheSingleton.getInstance(context, 1L << 20, folder.getName()).simpleCache;
    return cache;
  }

  private static void store(SimpleCache cache) throws Exception {
    cache.startReadWrite(KEY, 0, 4);
    File file = cache.startFile(KEY, 0, 4);
    Files.write(file.toPath(), new byte[4]);
    cache.commitFile(file, 4);
  }

  /** How many caches the database holds an index of. */
  private long indexes() throws Exception {
    cache.checkInitialization();
    try (StandaloneDatabaseProvider database = new StandaloneDatabaseProvider(context)) {
      return DatabaseUtils.queryNumEntries(
          database.getReadableDatabase(), "sqlite_master", "name LIKE 'ExoPlayerCacheIndex%'");
    }
  }

  @Test
  public void aClearedCache_leavesNoOldIndex() throws Exception {
    store(launch());
    cache.release();
    Util.recursiveDelete(folder);

    store(launch());

    assertEquals(1, indexes());
    assertTrue(launch().isCached(KEY, 0, 4));
  }

  @Test
  public void aCacheWithoutItsMarker_leavesNoOldIndex() throws Exception {
    store(launch());
    for (File file : folder.listFiles()) {
      if (file.getName().endsWith(".uid")) assertTrue(file.delete());
    }

    // The cache drops what it does not know, with its old index or without.
    assertFalse(launch().isCached(KEY, 0, 4));
    assertEquals(1, indexes());
  }

  @Test
  public void aFolderThatCannotBeListed_keepsItsIndex() throws Exception {
    store(launch());
    assertTrue(folder.setReadable(false));
    launch();
    assertTrue(folder.setReadable(true));

    assertTrue(launch().isCached(KEY, 0, 4));
  }
}
