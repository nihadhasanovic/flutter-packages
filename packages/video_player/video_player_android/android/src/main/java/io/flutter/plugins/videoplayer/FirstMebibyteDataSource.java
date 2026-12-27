// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.net.Uri;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpUtil;
import androidx.media3.datasource.TransferListener;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;

/**
 * Asks for a file that the CDN was asked for ahead ({@link PlaylistMemory#isInCdn}) in parts: its
 * first mebibyte, its second one, then the rest.
 *
 * <p>A byte asked for ahead brings the CDN the mebibyte it lies in, not all of the file. Asked for
 * whole, a bigger file was a miss all the same, its first byte after 340-419 ms; a range inside the
 * first mebibyte came after 23-30 ms (15 files), one inside the second after 21 ms (22 files). A
 * video starts with less than two: some need more than one, as their sound lies late in the file.
 */
@UnstableApi
final class FirstMebibyteDataSource implements DataSource {
  static final long MEBIBYTE = 1 << 20;

  private final DataSource upstream;

  /** What is left to ask for once the first mebibyte is read. */
  private final Queue<DataSpec> rest = new ArrayDeque<>();

  FirstMebibyteDataSource(@NonNull DataSource upstream) {
    this.upstream = upstream;
  }

  @Override
  public void addTransferListener(@NonNull TransferListener transferListener) {
    upstream.addTransferListener(transferListener);
  }

  @Override
  public long open(@NonNull DataSpec dataSpec) throws IOException {
    rest.clear();
    if (dataSpec.length != C.LENGTH_UNSET
        || dataSpec.position >= MEBIBYTE
        || !PlaylistMemory.isInCdn(dataSpec.uri)) {
      return upstream.open(dataSpec);
    }
    long firstLength = MEBIBYTE - dataSpec.position;
    upstream.open(dataSpec.subrange(0, firstLength));
    long fileSize = HttpUtil.getDocumentSize(contentRange());
    if (fileSize == C.LENGTH_UNSET) {
      rest.add(dataSpec.subrange(firstLength));
    } else if (fileSize > MEBIBYTE) {
      long secondLength = Math.min(fileSize - MEBIBYTE, MEBIBYTE);
      rest.add(dataSpec.subrange(firstLength, secondLength));
      if (fileSize > 2 * MEBIBYTE) {
        rest.add(dataSpec.subrange(firstLength + secondLength));
      }
    }
    return fileSize == C.LENGTH_UNSET ? C.LENGTH_UNSET : fileSize - dataSpec.position;
  }

  @Nullable
  private String contentRange() {
    List<String> values = upstream.getResponseHeaders().get("Content-Range");
    return values == null || values.isEmpty() ? null : values.get(0);
  }

  @Override
  public int read(@NonNull byte[] buffer, int offset, int length) throws IOException {
    int read = upstream.read(buffer, offset, length);
    if (read != C.RESULT_END_OF_INPUT || rest.isEmpty()) {
      return read;
    }
    DataSpec next = rest.remove();
    upstream.close();
    upstream.open(next);
    return upstream.read(buffer, offset, length);
  }

  @Nullable
  @Override
  public Uri getUri() {
    return upstream.getUri();
  }

  @NonNull
  @Override
  public Map<String, List<String>> getResponseHeaders() {
    return upstream.getResponseHeaders();
  }

  @Override
  public void close() throws IOException {
    rest.clear();
    upstream.close();
  }
}
