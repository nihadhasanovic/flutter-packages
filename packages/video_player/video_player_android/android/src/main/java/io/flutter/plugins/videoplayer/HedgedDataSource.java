// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import android.net.Uri;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.BaseDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSourceUtil;
import androidx.media3.datasource.DataSpec;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Asks a second time, over a new connection, when the video the user waits for has had no answer
 * for {@link #HEDGE_AFTER_MS}, and reads from whichever answers first. A request sent into a short
 * network gap is answered only when TCP sends it again, seconds after the network is back. The
 * second is sent again once it failed, never while it may still be answered.
 *
 * <p>Only until the video can start: its playlists and first segment. The transfer listeners hear
 * of the request that is read from, never of the other one.
 */
@UnstableApi
final class HedgedDataSource extends BaseDataSource {
  static final long HEDGE_AFTER_MS = 1000;

  /** How often a request without an answer looks whether the user is on its video by now. */
  private static final long LOOK_INTERVAL_MS = 100;

  static final ExecutorService requests = Executors.newCachedThreadPool();

  private final DataSource.Factory first;
  private final DataSource.Factory second;
  private final BooleanSupplier isStarting;
  private final BooleanSupplier isWaitedFor;

  @Nullable private DataSource current;
  private boolean isTransferring;

  HedgedDataSource(
      @NonNull DataSource.Factory first,
      @NonNull DataSource.Factory second,
      @NonNull BooleanSupplier isStarting,
      @NonNull BooleanSupplier isWaitedFor) {
    super(/* isNetwork= */ true);
    this.first = first;
    this.second = second;
    this.isStarting = isStarting;
    this.isWaitedFor = isWaitedFor;
  }

  @Override
  public long open(@NonNull DataSpec dataSpec) throws IOException {
    transferInitializing(dataSpec);
    long length;
    if (isStarting.getAsBoolean()) {
      length = race(dataSpec);
    } else {
      current = first.createDataSource();
      length = current.open(dataSpec);
    }
    isTransferring = true;
    transferStarted(dataSpec);
    return length;
  }

  private long race(DataSpec dataSpec) throws IOException {
    Race race = new Race();
    synchronized (race) {
      // A source of its own for each request: the one that loses is still in use on its thread.
      race.ask(first.createDataSource(), dataSpec, /* isFirst= */ true);
      long askedAt = System.nanoTime();
      try {
        while (race.winner == null && race.pending > 0) {
          // Only the first is out: the second was not sent yet, or could not connect.
          if (race.pending == 1
              && race.failure == null
              && System.nanoTime() - askedAt >= TimeUnit.MILLISECONDS.toNanos(HEDGE_AFTER_MS)
              && isWaitedFor.getAsBoolean()) {
            askedAt = System.nanoTime();
            if (Vpm.isEnabled()) Vpm.log("asked again file=" + dataSpec.uri.getLastPathSegment());
            race.ask(second.createDataSource(), dataSpec, /* isFirst= */ false);
          }
          race.wait(LOOK_INTERVAL_MS);
        }
      } catch (InterruptedException e) {
        // One may have answered just now.
        if (race.winner != null) DataSourceUtil.closeQuietly(race.winner);
        Thread.currentThread().interrupt();
        throw new InterruptedIOException();
      } finally {
        race.isOver = true;
      }
      if (race.winner == null) {
        // The first request's, as without a second one.
        if (race.failure instanceof IOException) throw (IOException) race.failure;
        throw (RuntimeException) race.failure;
      }
      current = race.winner;
      return race.length;
    }
  }

  /** The requests for one {@link #open}; guarded by itself. */
  private static final class Race {
    Race() {}

    @Nullable DataSource winner;
    @Nullable Exception failure;
    long length;
    int pending;
    boolean isOver;

    void ask(DataSource source, DataSpec dataSpec, boolean isFirst) {
      pending++;
      requests.execute(
          () -> {
            Exception error = null;
            long answered = 0;
            try {
              answered = source.open(dataSpec);
            } catch (IOException | RuntimeException e) {
              error = e;
            }
            synchronized (this) {
              pending--;
              notifyAll();
              if (error == null && !isOver) {
                isOver = true;
                winner = source;
                length = answered;
                return;
              }
              if (isFirst) failure = error;
            }
            DataSourceUtil.closeQuietly(source);
          });
    }
  }

  @Override
  public int read(@NonNull byte[] buffer, int offset, int length) throws IOException {
    int read = current.read(buffer, offset, length);
    if (read > 0) bytesTransferred(read);
    return read;
  }

  @Nullable
  @Override
  public Uri getUri() {
    return current == null ? null : current.getUri();
  }

  @NonNull
  @Override
  public Map<String, List<String>> getResponseHeaders() {
    return current == null ? Collections.emptyMap() : current.getResponseHeaders();
  }

  @Override
  public void close() throws IOException {
    DataSource closing = current;
    current = null;
    try {
      if (closing != null) closing.close();
    } finally {
      if (isTransferring) {
        isTransferring = false;
        transferEnded();
      }
    }
  }
}
