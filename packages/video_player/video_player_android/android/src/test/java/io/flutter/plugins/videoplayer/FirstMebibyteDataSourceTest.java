// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import android.net.Uri;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSourceUtil;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public final class FirstMebibyteDataSourceTest {
  private static final Uri SEGMENT = Uri.parse("https://cdn.example/abc_720_00001.ts");
  private static final int MEBIBYTE = (int) FirstMebibyteDataSource.MEBIBYTE;

  /** A server that answers a range as one, over a player's HTTP data source. */
  private static final class FakeServer implements DataSource {
    final byte[] file;
    final List<String> asked = new ArrayList<>();
    private int position;
    private int end;
    private Map<String, List<String>> headers = Collections.emptyMap();

    FakeServer(int size) {
      file = new byte[size];
      new Random(1).nextBytes(file);
    }

    @Override
    public long open(DataSpec dataSpec) {
      boolean isBounded = dataSpec.length != C.LENGTH_UNSET;
      asked.add(dataSpec.position + "-" + (isBounded ? dataSpec.position + dataSpec.length : ""));
      position = (int) dataSpec.position;
      end = isBounded ? (int) Math.min(file.length, position + dataSpec.length) : file.length;
      headers =
          position == 0 && !isBounded
              ? Collections.emptyMap()
              : Collections.singletonMap(
                  "Content-Range",
                  Collections.singletonList(
                      "bytes " + position + "-" + (end - 1) + "/" + file.length));
      return isBounded ? dataSpec.length : end - position;
    }

    @Override
    public int read(@NonNull byte[] buffer, int offset, int length) {
      if (position == end) return C.RESULT_END_OF_INPUT;
      int count = Math.min(length, end - position);
      System.arraycopy(file, position, buffer, offset, count);
      position += count;
      return count;
    }

    @NonNull
    @Override
    public Map<String, List<String>> getResponseHeaders() {
      return headers;
    }

    @Override
    public void addTransferListener(@NonNull TransferListener transferListener) {}

    @Nullable
    @Override
    public Uri getUri() {
      return SEGMENT;
    }

    @Override
    public void close() {}
  }

  @After
  public void tearDown() {
    PlaylistMemory.clear();
  }

  /** Reads {@code dataSpec} from {@code server}: the right bytes, as many as told, whatever is asked. */
  private static void readAll(FakeServer server, DataSpec dataSpec) throws IOException {
    DataSource source = new FirstMebibyteDataSource(server);
    long length = source.open(dataSpec);
    byte[] read = DataSourceUtil.readToEnd(source);
    source.close();
    assertEquals(length, read.length);
    int start = (int) dataSpec.position;
    assertArrayEquals(Arrays.copyOfRange(server.file, start, start + read.length), read);
  }

  @Test
  public void aBigFileInTheCdnIsAskedForInParts() throws IOException {
    PlaylistMemory.setInCdn(SEGMENT);
    FakeServer server = new FakeServer(MEBIBYTE + 500_000);
    readAll(server, new DataSpec(SEGMENT));
    assertEquals(Arrays.asList("0-1048576", "1048576-1548576"), server.asked);

    FakeServer twoMebibytes = new FakeServer(2 * MEBIBYTE);
    readAll(twoMebibytes, new DataSpec(SEGMENT));
    assertEquals(Arrays.asList("0-1048576", "1048576-2097152"), twoMebibytes.asked);

    FakeServer more = new FakeServer(2 * MEBIBYTE + 500_000);
    readAll(more, new DataSpec(SEGMENT));
    assertEquals(Arrays.asList("0-1048576", "1048576-2097152", "2097152-"), more.asked);
  }

  @Test
  public void goesOnInsideTheFirstMebibyteAndPastIt() throws IOException {
    PlaylistMemory.setInCdn(SEGMENT);
    FakeServer server = new FakeServer(MEBIBYTE + 500_000);
    readAll(server, new DataSpec(SEGMENT, 300_000, C.LENGTH_UNSET));
    readAll(server, new DataSpec(SEGMENT, MEBIBYTE, C.LENGTH_UNSET));
    assertEquals(
        Arrays.asList("300000-1048576", "1048576-1548576", "1048576-"), server.asked);
  }

  @Test
  public void aFileOfAMebibyteOrLessIsAskedForOnce() throws IOException {
    PlaylistMemory.setInCdn(SEGMENT);
    for (int size : new int[] {200_000, MEBIBYTE}) {
      FakeServer server = new FakeServer(size);
      readAll(server, new DataSpec(SEGMENT));
      assertEquals(Collections.singletonList("0-1048576"), server.asked);
    }
  }

  @Test
  public void otherFilesAndRangesAreAskedForAsTheyAre() throws IOException {
    FakeServer server = new FakeServer(MEBIBYTE + 500_000);
    readAll(server, new DataSpec(SEGMENT));
    PlaylistMemory.setInCdn(SEGMENT);
    readAll(server, new DataSpec(SEGMENT, 0, 160_000));
    assertEquals(Arrays.asList("0-", "0-160000"), server.asked);
  }

  @Test
  public void leftInTheFirstMebibyteTheRestIsNotAskedFor() throws IOException {
    PlaylistMemory.setInCdn(SEGMENT);
    FakeServer server = new FakeServer(MEBIBYTE + 500_000);
    DataSource source = new FirstMebibyteDataSource(server);
    source.open(new DataSpec(SEGMENT));
    assertEquals(1000, source.read(new byte[1000], 0, 1000));
    source.close();
    assertEquals(Collections.singletonList("0-1048576"), server.asked);
  }
}
