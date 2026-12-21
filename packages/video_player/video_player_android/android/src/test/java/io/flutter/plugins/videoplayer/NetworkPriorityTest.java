// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import androidx.media3.common.Player;
import org.junit.After;
import org.junit.Test;

public final class NetworkPriorityTest {
  private static final long LOW = NetworkPriority.STARVED_BUFFER_MS - 1;
  private static final long ENOUGH = NetworkPriority.STARVED_BUFFER_MS;

  @After
  public void tearDown() {
    NetworkPriority.setForegroundStarvedForTest(false);
    NetworkPriority.setInitializingForTest(false);
    NetworkPriority.setFastNetworkForTest(false);
    NetworkPriority.setNeighbourNotReadyForTest(false);
    NetworkPriority.setStarvedUrlForTest(null);
  }

  @Test
  public void aPlayingLoadingPlayerShortOfBufferIsStarved() {
    assertTrue(NetworkPriority.isStarved(true, true, Player.STATE_READY, LOW, false));
    assertTrue(NetworkPriority.isStarved(true, true, Player.STATE_BUFFERING, 0, false));
  }

  @Test
  public void enoughBufferPausedNotLoadingOrFinishedIsNotStarved() {
    assertFalse(NetworkPriority.isStarved(true, true, Player.STATE_READY, ENOUGH, false));
    assertFalse(NetworkPriority.isStarved(false, true, Player.STATE_BUFFERING, 0, false));
    assertFalse(NetworkPriority.isStarved(true, false, Player.STATE_READY, 0, false));
    assertFalse(NetworkPriority.isStarved(true, true, Player.STATE_ENDED, 0, false));
    assertFalse(NetworkPriority.isStarved(true, true, Player.STATE_IDLE, 0, false));
  }

  @Test
  public void awaitReturnsAtOnceWhenNotStarved() throws InterruptedException {
    assertEquals(0, NetworkPriority.awaitPlayers(() -> false));
  }

  @Test
  public void awaitStopsWhenCanceled() throws InterruptedException {
    NetworkPriority.setForegroundStarvedForTest(true);
    long waited = NetworkPriority.awaitPlayers(() -> true);
    assertTrue(waited < NetworkPriority.MAX_PRELOAD_WAIT_MS);
  }

  @Test
  public void aPlayerBufferingWithoutADurationIsInitializing() {
    long unset = androidx.media3.common.C.TIME_UNSET;
    assertTrue(NetworkPriority.isInitializing(Player.STATE_BUFFERING, true, unset));
    assertFalse(NetworkPriority.isInitializing(Player.STATE_BUFFERING, true, 10_000));
    assertFalse(NetworkPriority.isInitializing(Player.STATE_BUFFERING, false, unset));
    assertFalse(NetworkPriority.isInitializing(Player.STATE_READY, true, unset));
  }

  @Test
  public void preloadsWaitForAStarvedOrInitializingPlayer() {
    assertFalse(NetworkPriority.shouldPreloadsWait());
    NetworkPriority.setInitializingForTest(true);
    assertTrue(NetworkPriority.shouldPreloadsWait());
    assertFalse(NetworkPriority.isForegroundStarved());
    NetworkPriority.setInitializingForTest(false);
    NetworkPriority.setForegroundStarvedForTest(true);
    assertTrue(NetworkPriority.shouldPreloadsWait());
  }

  @Test
  public void onAFastNetworkAVideoWithItsFirstSegmentIsNotStarved() {
    // A 2 s segment buffered: starved on a slow network, not on a fast one.
    assertTrue(NetworkPriority.isStarved(true, true, Player.STATE_READY, 2000, false));
    assertFalse(NetworkPriority.isStarved(true, true, Player.STATE_READY, 2000, true));
    assertTrue(
        NetworkPriority.isStarved(
            true,
            true,
            Player.STATE_READY,
            NetworkPriority.FAST_NETWORK_STARVED_BUFFER_MS - 1,
            true));
  }

  @Test
  public void aPlayingVideoStalledIsStarvedUntilItPlaysAgain() {
    // After a stall it resumes at 2 s buffered, over the fast network's 1 s.
    assertTrue(NetworkPriority.isStarved(true, true, Player.STATE_BUFFERING, 1500, true));
    assertFalse(NetworkPriority.isStarved(true, true, Player.STATE_READY, 1500, true));
  }

  @Test
  public void onAFastNetworkPreloadsWaitForAStarvedPlayerOrANeighbourNotReady() {
    NetworkPriority.setFastNetworkForTest(true);
    NetworkPriority.setInitializingForTest(true);
    assertFalse(NetworkPriority.shouldPreloadsWait());
    NetworkPriority.setNeighbourNotReadyForTest(true);
    assertTrue(NetworkPriority.shouldPreloadsWait());
    NetworkPriority.setNeighbourNotReadyForTest(false);
    NetworkPriority.setForegroundStarvedForTest(true);
    assertTrue(NetworkPriority.shouldPreloadsWait());
  }

  @Test
  public void onASlowNetworkANeighbourNotReadyChangesNothing() {
    NetworkPriority.setNeighbourNotReadyForTest(true);
    assertFalse(NetworkPriority.shouldPreloadsWait());
    assertFalse(NetworkPriority.shouldPlayingYield(10_000_000L));
  }

  @Test
  public void aLeftVideoWaitsOnlyForAnotherStarvedVideo() {
    assertFalse(NetworkPriority.shouldHeldVideoWait("a"));
    NetworkPriority.setForegroundStarvedForTest(true);
    assertTrue(NetworkPriority.shouldHeldVideoWait("a"));
    NetworkPriority.setStarvedUrlForTest("b");
    assertTrue(NetworkPriority.shouldHeldVideoWait("a"));
    assertFalse(NetworkPriority.shouldHeldVideoWait("b"));
  }

  @Test
  public void aPausedPlayerBufferingHasNotReachedItsFirstFrame() {
    assertTrue(NetworkPriority.isNeighbourNotReady(false, Player.STATE_BUFFERING));
    assertFalse(NetworkPriority.isNeighbourNotReady(false, Player.STATE_READY));
    assertFalse(NetworkPriority.isNeighbourNotReady(false, Player.STATE_IDLE));
    assertFalse(NetworkPriority.isNeighbourNotReady(true, Player.STATE_BUFFERING));
  }

  @Test
  public void onAFastNetworkThePlayingPlayerYieldsToANeighbourOnlyAboveTheStarvedBuffer() {
    long starvedUs = NetworkPriority.FAST_NETWORK_STARVED_BUFFER_MS * 1000;
    NetworkPriority.setFastNetworkForTest(true);
    assertFalse(NetworkPriority.shouldPlayingYield(starvedUs));
    NetworkPriority.setNeighbourNotReadyForTest(true);
    assertTrue(NetworkPriority.shouldPlayingYield(starvedUs));
    assertFalse(NetworkPriority.shouldPlayingYield(starvedUs - 1));
  }
}
