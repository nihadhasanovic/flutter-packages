// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.net.Uri;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The video the app saved, in its files folder, for its first screen at the next launch. The
 * plugin downloads its playlists and first segment as the app's activity attaches, before Dart runs
 * and can ask for them, so that the video's player finds them in the cache.
 */
final class LaunchPreload {
  /** The file the app writes when it is hidden, and deletes at sign-out. */
  static final String FILE_NAME = "launch_video.json";

  /** An older file is not used: the app's first screen has likely changed. */
  static final long MAX_AGE_MS = 3L * 24 * 60 * 60 * 1000;

  /** Larger is not a launch file: it holds an address and two short values. */
  private static final int MAX_FILE_BYTES = 16 * 1024;

  @NonNull final String uri;
  @NonNull final String cacheDirectory;
  final long maxCacheBytes;

  private LaunchPreload(@NonNull String uri, @NonNull String cacheDirectory, long maxCacheBytes) {
    this.uri = uri;
    this.cacheDirectory = cacheDirectory;
    this.maxCacheBytes = maxCacheBytes;
  }

  /**
   * The video saved in {@code file}, or null when there is none, it is older than {@link
   * #MAX_AGE_MS} at {@code nowMs}, or the file is not a valid one: the file is the app's own, but
   * a damaged one must load nothing else.
   */
  @Nullable
  static LaunchPreload read(@NonNull File file, long nowMs) {
    if (!file.isFile() || file.length() > MAX_FILE_BYTES) {
      return null;
    }
    if (nowMs - file.lastModified() > MAX_AGE_MS) {
      return null;
    }
    final JSONObject saved;
    try {
      saved = new JSONObject(readText(file));
    } catch (IOException | JSONException e) {
      return null;
    }
    String uri = saved.optString("url");
    String cacheDirectory = saved.optString("cacheDirectory");
    long maxCacheBytes = saved.optLong("maxCacheBytes", 0);
    if (!isHlsUrl(uri) || !isFolderName(cacheDirectory) || maxCacheBytes <= 0) {
      return null;
    }
    return new LaunchPreload(uri, cacheDirectory, maxCacheBytes);
  }

  /** An HLS playlist on the web, the only kind a feed player streams. */
  private static boolean isHlsUrl(@NonNull String url) {
    Uri uri = Uri.parse(url);
    String scheme = uri.getScheme();
    String host = uri.getHost();
    String path = uri.getPath();
    return ("https".equals(scheme) || "http".equals(scheme))
        && host != null
        && !host.isEmpty()
        && path != null
        && path.endsWith(".m3u8");
  }

  /** A folder of the app's cache folder: the cache is created there. */
  private static boolean isFolderName(@NonNull String name) {
    return !name.isEmpty()
        && !name.equals(".")
        && !name.equals("..")
        && name.indexOf('/') < 0
        && name.indexOf('\\') < 0;
  }

  @NonNull
  private static String readText(@NonNull File file) throws IOException {
    try (InputStream in = new FileInputStream(file)) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      int read;
      while ((read = in.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
      return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
  }
}
