// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import android.content.ComponentCallbacks2;
import android.os.Looper;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.Format;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.PlayerMessage;
import androidx.media3.exoplayer.video.VideoFrameMetadataListener;
import io.flutter.plugin.common.BinaryMessenger;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel;
import io.flutter.plugin.common.StandardMethodCodec;
import io.flutter.view.TextureRegistry;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.MockedConstruction;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;

@RunWith(RobolectricTestRunner.class)
public class FeedPlayerPoolTest {
  private static final int PLAYERS = 3;

  private final List<ExoPlayer> players = new ArrayList<>();
  private MockedConstruction<ExoPlayer.Builder> builders;
  private FeedPlayerPool pool;
  private long generation;

  @Before
  public void setUp() {
    builders =
        mockConstruction(
            ExoPlayer.Builder.class,
            (builder, context) -> {
              ExoPlayer player = mock(ExoPlayer.class);
              when(player.getPlaybackState()).thenReturn(Player.STATE_IDLE);
              when(player.getAudioAttributes()).thenReturn(AudioAttributes.DEFAULT);
              when(player.getVideoSize()).thenReturn(VideoSize.UNKNOWN);
              PlayerMessage message = mock(PlayerMessage.class);
              // Runs at once, as if the playback thread had taken it.
              when(player.createMessage(any()))
                  .thenAnswer(
                      call -> {
                        call.<PlayerMessage.Target>getArgument(0).handleMessage(0, null);
                        return message;
                      });
              when(message.setLooper(any())).thenReturn(message);
              players.add(player);
              when(builder.setUsePlatformDiagnostics(anyBoolean())).thenReturn(builder);
              when(builder.build()).thenReturn(player);
            });
    pool = newPool(mock(BinaryMessenger.class));
    call("create", create());
  }

  private static FeedPlayerPool newPool(BinaryMessenger messenger) {
    TextureRegistry textures = mock(TextureRegistry.class);
    when(textures.createSurfaceProducer())
        .thenAnswer(call -> mock(TextureRegistry.SurfaceProducer.class));
    return new FeedPlayerPool(
        RuntimeEnvironment.getApplication(), messenger, textures, url -> null);
  }

  private static Map<String, Object> create() {
    Map<String, Object> create = new HashMap<>();
    create.put("count", PLAYERS);
    create.put("maxCacheBytes", 1L << 20);
    create.put("maxFileBytes", 1L << 20);
    create.put("enableCache", false);
    create.put("buffer", buffer());
    return create;
  }

  @After
  public void tearDown() {
    pool.dispose();
    // The network sampler sees no players and stops, for the next test.
    Shadows.shadowOf(Looper.getMainLooper())
        .idleFor(NetworkPriority.SAMPLE_INTERVAL_MS, TimeUnit.MILLISECONDS);
    builders.close();
  }

  private static Map<String, Object> buffer() {
    Map<String, Object> buffer = new HashMap<>();
    for (String ms :
        new String[] {
          "minBufferMs",
          "maxBufferMs",
          "bufferForPlaybackMs",
          "bufferForPlaybackAfterRebufferMs",
          "minDurationForQualityIncreaseMs",
          "maxDurationForQualityDecreaseMs",
          "minDurationToRetainAfterDiscardMs",
          "maxWidthToDiscard",
          "maxHeightToDiscard"
        }) {
      buffer.put(ms, 1000);
    }
    buffer.put("bandwidthFraction", 0.85);
    buffer.put("bufferedFractionToLiveEdgeForQualityIncrease", 0.75);
    return buffer;
  }

  private void call(String method, Map<String, Object> arguments) {
    pool.onMethodCall(new MethodCall(method, arguments), mock(MethodChannel.Result.class));
  }

  private void call(String method, int player) {
    call(method, new HashMap<>(Map.of("player", player)));
  }

  private Map<String, Object> load(int player) {
    Map<String, Object> load = new HashMap<>();
    load.put("player", player);
    load.put("url", "https://example.com/" + player + ".m3u8");
    load.put("generation", generation++);
    load.put("buffer", buffer());
    return load;
  }

  /** The player draws a new frame after its play. */
  private void moves(int player) {
    ArgumentCaptor<VideoFrameMetadataListener> frames =
        ArgumentCaptor.forClass(VideoFrameMetadataListener.class);
    verify(players.get(player)).addVideoFrameMetadataListener(frames.capture());
    frames
        .getValue()
        .onVideoFrameAboutToBeRendered(
            40_000, System.nanoTime(), new Format.Builder().build(), null);
    Shadows.shadowOf(Looper.getMainLooper()).idle();
  }

  @Test
  public void aVideoLoadsWithTheVolumeSentWithIt() {
    Map<String, Object> muted = load(1);
    muted.put("volume", 0.0);

    call("prepare", muted);

    InOrder order = inOrder(players.get(1));
    order.verify(players.get(1)).prepare();
    order.verify(players.get(1)).setVolume(0f);
  }
}
