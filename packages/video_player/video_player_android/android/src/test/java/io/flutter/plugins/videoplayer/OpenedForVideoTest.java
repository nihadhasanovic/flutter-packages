// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import androidx.media3.datasource.cache.SimpleCache;
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding;
import io.flutter.plugin.common.StandardMessageCodec;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

/** An app started by a link or a notification to show a video opens the video cache at once. */
@RunWith(RobolectricTestRunner.class)
public class OpenedForVideoTest {
  private final Application context = RuntimeEnvironment.getApplication();
  private final File folder = new File(context.getCacheDir(), "last");
  private Field instance;
  private Object otherTestsInstance;

  @Before
  public void setUp() throws Exception {
    instance = SimpleCacheSingleton.class.getDeclaredField("instance");
    instance.setAccessible(true);
    otherTestsInstance = instance.get(null);
    instance.set(null, null);
  }

  @After
  public void tearDown() throws Exception {
    SimpleCacheSingleton opened = (SimpleCacheSingleton) instance.get(null);
    if (opened != null) opened.simpleCache.release();
    instance.set(null, otherTestsInstance);
  }

  private void lastLaunchUsed(Map<String, Object> setup) throws Exception {
    ByteBuffer message = StandardMessageCodec.INSTANCE.encodeMessage(setup);
    byte[] bytes = new byte[message.flip().remaining()];
    message.get(bytes);
    Files.write(new File(context.getFilesDir(), FeedPlayerPool.SETUP_FILE_NAME).toPath(), bytes);
  }

  /** Whether the cache opens as the app's screen starts with {@code intent}, or is restored. */
  private boolean opensTheCache(Intent intent, Bundle savedState) throws Exception {
    Activity activity = mock(Activity.class);
    when(activity.getApplicationContext()).thenReturn(context);
    when(activity.getIntent()).thenReturn(intent);
    ActivityPluginBinding screen = mock(ActivityPluginBinding.class);
    when(screen.getActivity()).thenReturn(activity);
    doAnswer(
            call -> {
              ActivityPluginBinding.OnSaveInstanceStateListener listener = call.getArgument(0);
              listener.onRestoreInstanceState(savedState);
              return null;
            })
        .when(screen)
        .addOnSaveStateListener(any());
    new VideoPlayerPlugin().onAttachedToActivity(screen);
    for (int i = 0; i < 50 && !SimpleCache.isCacheFolderLocked(folder); i++) Thread.sleep(10);
    return SimpleCache.isCacheFolderLocked(folder);
  }

  private static Intent link(String link) {
    return new Intent(Intent.ACTION_VIEW, Uri.parse(link));
  }

  private static Intent launcher() {
    return new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
  }

  @Test
  public void aReelsLink_opensTheCacheTheLastLaunchUsed() throws Exception {
    lastLaunchUsed(
        Map.of("enableCache", true, "cacheDirectory", "last", "maxCacheBytes", 1000000));

    assertTrue(opensTheCache(link("buzzer://reels/1"), null));
  }

  @Test
  public void aStartFromTheLauncher_leavesTheCacheClosed() throws Exception {
    lastLaunchUsed(
        Map.of("enableCache", true, "cacheDirectory", "last", "maxCacheBytes", 1000000));

    assertFalse(opensTheCache(launcher(), null));
  }

  @Test
  public void aRestoredScreen_leavesTheCacheClosed() throws Exception {
    lastLaunchUsed(
        Map.of("enableCache", true, "cacheDirectory", "last", "maxCacheBytes", 1000000));

    assertFalse(opensTheCache(link("buzzer://reels/1"), new Bundle()));
  }

  @Test
  public void aCacheThatWasOffOrWhoseSizeIsNotKnown_staysClosed() throws Exception {
    lastLaunchUsed(
        Map.of("enableCache", false, "cacheDirectory", "last", "maxCacheBytes", 1000000));
    LaunchDownload.openCache(context);
    lastLaunchUsed(Map.of("enableCache", true, "cacheDirectory", "last"));
    LaunchDownload.openCache(context);

    assertNull(instance.get(null));
  }

  @Test
  public void linksAndNotificationsOfReelsPostsAndProfiles_areOpenedForVideo() {
    for (String link :
        new String[] {
          "buzzer://home/reels/1",
          "buzzer://profile/name",
          "https://example.com/home/reels/1/title",
          "https://example.com/post/1",
          "https://example.com/profile/name/"
        }) {
      assertTrue(link, VideoPlayerPlugin.isOpenedForVideo(link(link)));
    }
    assertTrue(VideoPlayerPlugin.isOpenedForVideo(launcher().putExtra("type", "SOCIAL")));
  }

  @Test
  public void otherStarts_areNot() {
    for (String link :
        new String[] {
          "buzzer://create-story", "https://example.com/blog/1", "buzzer://payment/1"
        }) {
      assertFalse(link, VideoPlayerPlugin.isOpenedForVideo(link(link)));
    }
    assertFalse(VideoPlayerPlugin.isOpenedForVideo(null));
    assertFalse(VideoPlayerPlugin.isOpenedForVideo(launcher().putExtra("type", "CHAT")));
    assertFalse(
        VideoPlayerPlugin.isOpenedForVideo(new Intent(Intent.ACTION_SEND).setType("video/mp4")));
  }

  @Test
  public void theOldIntentOfAStartFromTheRecentApps_isNotOpenedForVideo() {
    Intent link = link("buzzer://reels/1").addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY);
    Intent message =
        launcher()
            .putExtra("type", "SOCIAL")
            .addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY);

    assertFalse(VideoPlayerPlugin.isOpenedForVideo(link));
    assertFalse(VideoPlayerPlugin.isOpenedForVideo(message));
  }
}
