// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

import AVFoundation
import Network
import SJMediaCacheServer
import Testing
@preconcurrency @testable import video_player_avfoundation
#if canImport(video_player_avfoundation_objc)
  import video_player_avfoundation_objc
#endif

#if os(iOS)
  import Flutter
#else
  import FlutterMacOS
#endif

private let mp4TestURI =
  "https://flutter.github.io/assets-for-api-docs/assets/videos/bee.mp4"
private let hlsTestURI =
  "https://flutter.github.io/assets-for-api-docs/assets/videos/hls/bee.m3u8"
private let mp3AudioTestURI =
  "https://flutter.github.io/assets-for-api-docs/assets/audio/rooster.mp3"
private let hlsAudioTestURI =
  "https://flutter.github.io/assets-for-api-docs/assets/videos/hls/bee_audio_only.m3u8"

// One at a time: the cache managers of all tests share one cache server.
@Suite(.serialized) @MainActor struct VideoPlayerTests {

  @Test func blankVideoBugWithEncryptedVideoStreamAndInvertedAspectRatioBugForSomeVideoStream()
    throws
  {
    // This is to fix 2 bugs: 1. blank video for encrypted video streams on iOS 16
    // (https://github.com/flutter/flutter/issues/111457) and 2. swapped width and height for some
    // video streams (not just iOS 16).  (https://github.com/flutter/flutter/issues/109116). An
    // invisible AVPlayerLayer is used to overwrite the protection of pixel buffers in those streams
    // for issue #1, and restore the correct width and height for issue #2.
    #if os(iOS)
      let view = UIView(frame: CGRect(x: 0, y: 0, width: 10, height: 10))
      let viewController = UIViewController()
      viewController.view = view
      let viewProvider = StubViewProvider(viewController: viewController)
    #else
      let view = NSView(frame: NSRect(x: 0, y: 0, width: 10, height: 10))
      view.wantsLayer = true
      let viewProvider = StubViewProvider(view: view)
    #endif
    let videoPlayerPlugin = try createInitializedPlugin(viewProvider: viewProvider)

    let identifiers = try videoPlayerPlugin.createTexturePlayer(
      options: CreationOptions(uri: mp4TestURI, httpHeaders: [:]))
    let player =
      videoPlayerPlugin.playersByIdentifier[identifiers.playerId] as! FVPTextureBasedVideoPlayer

    #expect(player.playerLayer.superlayer == view.layer)
  }

  @Test func playerForPlatformViewDoesNotRegisterTexture() throws {
    let textureRegistry = TestTextureRegistry()
    let stubDisplayLinkFactory = StubFVPDisplayLinkFactory()
    let videoPlayerPlugin = try createInitializedPlugin(
      displayLinkFactory: stubDisplayLinkFactory,
      textureRegistry: textureRegistry)

    _ = try videoPlayerPlugin.createPlatformViewPlayer(
      options: CreationOptions(uri: hlsTestURI, httpHeaders: [:]))

    #expect(!textureRegistry.registeredTexture)
  }

  @Test func seekToWhilePausedStartsDisplayLinkTemporarily() async throws {
    let stubDisplayLinkFactory = StubFVPDisplayLinkFactory()
    let mockVideoOutput = TestPixelBufferSource()
    // Display link and frame updater wire-up is currently done in FVPVideoPlayerPlugin, so create
    // the player via the plugin instead of directly to include that logic in the test.
    let videoPlayerPlugin = try createInitializedPlugin(
      avFactory: StubFVPAVFactory(pixelBufferSource: mockVideoOutput),
      displayLinkFactory: stubDisplayLinkFactory)

    let identifiers = try videoPlayerPlugin.createTexturePlayer(
      options: CreationOptions(uri: hlsTestURI, httpHeaders: [:]))
    let player =
      videoPlayerPlugin.playersByIdentifier[identifiers.playerId] as! FVPTextureBasedVideoPlayer

    // Ensure that the video playback is paused before seeking.
    var error: FlutterError?
    player.pauseWithError(&error)
    #expect(error == nil)

    await asyncSeekTo(player: player, time: 1234)

    // Seeking to a new position should start the display link temporarily.
    #expect(stubDisplayLinkFactory.displayLink.running)

    // Simulate a buffer being available.
    var bufferRef: CVPixelBuffer?
    CVPixelBufferCreate(nil, 1, 1, kCVPixelFormatType_32BGRA, nil, &bufferRef)
    mockVideoOutput.pixelBuffer = bufferRef
    // Simulate a callback from the engine to request a new frame.
    stubDisplayLinkFactory.fireDisplayLink?()
    player.copyPixelBuffer()
    // Since a frame was found, and the video is paused, the display link should be paused again.
    #expect(!stubDisplayLinkFactory.displayLink.running)
  }

  @Test func initStartsDisplayLinkTemporarily() throws {
    let stubDisplayLinkFactory = StubFVPDisplayLinkFactory()
    let mockVideoOutput = TestPixelBufferSource()
    let videoPlayerPlugin = try createInitializedPlugin(
      avFactory: StubFVPAVFactory(pixelBufferSource: mockVideoOutput),
      displayLinkFactory: stubDisplayLinkFactory)

    let identifiers = try videoPlayerPlugin.createTexturePlayer(
      options: CreationOptions(uri: hlsTestURI, httpHeaders: [:]))

    // Init should start the display link temporarily.
    #expect(stubDisplayLinkFactory.displayLink.running)

    // Simulate a buffer being available.
    var bufferRef: CVPixelBuffer?
    CVPixelBufferCreate(nil, 1, 1, kCVPixelFormatType_32BGRA, nil, &bufferRef)
    mockVideoOutput.pixelBuffer = bufferRef
    // Simulate a callback from the engine to request a new frame.
    let player =
      videoPlayerPlugin.playersByIdentifier[identifiers.playerId] as! FVPTextureBasedVideoPlayer
    stubDisplayLinkFactory.fireDisplayLink?()
    player.copyPixelBuffer()
    // Since a frame was found, and the video is paused, the display link should be paused again.
    #expect(!stubDisplayLinkFactory.displayLink.running)
  }

  @Test func seekToWhilePlayingDoesNotStopDisplayLink() async throws {
    let stubDisplayLinkFactory = StubFVPDisplayLinkFactory()
    let mockVideoOutput = TestPixelBufferSource()
    let videoPlayerPlugin = try createInitializedPlugin(
      avFactory: StubFVPAVFactory(pixelBufferSource: mockVideoOutput),
      displayLinkFactory: stubDisplayLinkFactory)

    let identifiers = try videoPlayerPlugin.createTexturePlayer(
      options: CreationOptions(uri: hlsTestURI, httpHeaders: [:]))
    let player =
      videoPlayerPlugin.playersByIdentifier[identifiers.playerId] as! FVPTextureBasedVideoPlayer

    // Ensure that the video is playing before seeking.
    var error: FlutterError?
    player.playWithError(&error)
    #expect(error == nil)

    await asyncSeekTo(player: player, time: 1234)

    #expect(stubDisplayLinkFactory.displayLink.running)

    // Simulate a buffer being available.
    var bufferRef: CVPixelBuffer?
    CVPixelBufferCreate(nil, 1, 1, kCVPixelFormatType_32BGRA, nil, &bufferRef)
    mockVideoOutput.pixelBuffer = bufferRef
    // Simulate a callback from the engine to request a new frame.
    stubDisplayLinkFactory.fireDisplayLink?()
    // Since the video was playing, the display link should not be paused after getting a buffer.
    #expect(stubDisplayLinkFactory.displayLink.running)
  }

  @Test func pauseWhileWaitingForFrameDoesNotStopDisplayLink() throws {
    let stubDisplayLinkFactory = StubFVPDisplayLinkFactory()
    // Display link and frame updater wire-up is currently done in FVPVideoPlayerPlugin, so create
    // the player via the plugin instead of directly to include that logic in the test.
    let videoPlayerPlugin = try createInitializedPlugin(displayLinkFactory: stubDisplayLinkFactory)

    let identifiers = try videoPlayerPlugin.createTexturePlayer(
      options: CreationOptions(uri: hlsTestURI, httpHeaders: [:]))
    let player =
      videoPlayerPlugin.playersByIdentifier[identifiers.playerId] as! FVPTextureBasedVideoPlayer

    // Run a play/pause cycle to force the pause codepath to run completely.
    var error: FlutterError?
    player.playWithError(&error)
    #expect(error == nil)
    player.pauseWithError(&error)
    #expect(error == nil)

    // Since a buffer hasn't been available yet, the pause should not have stopped the display link.
    #expect(stubDisplayLinkFactory.displayLink.running)
  }

  @Test func disposeWhilePlayingStopsDisplayLink() async throws {
    let stubDisplayLinkFactory = StubFVPDisplayLinkFactory()
    let mockVideoOutput = TestPixelBufferSource()
    let videoPlayerPlugin = try createInitializedPlugin(
      avFactory: StubFVPAVFactory(pixelBufferSource: mockVideoOutput),
      displayLinkFactory: stubDisplayLinkFactory)

    var error: FlutterError?
    let identifiers = try videoPlayerPlugin.createTexturePlayer(
      options: CreationOptions(uri: hlsTestURI, httpHeaders: [:]))
    let player =
      videoPlayerPlugin.playersByIdentifier[identifiers.playerId] as! FVPTextureBasedVideoPlayer

    player.playWithError(&error)
    #expect(error == nil)
    player.disposeWithError(&error)
    #expect(error == nil)

    #expect(!stubDisplayLinkFactory.displayLink.running)
  }

  @Test func deregistersFromPlayer() throws {
    let videoPlayerPlugin = try createInitializedPlugin()

    let identifiers = try videoPlayerPlugin.createTexturePlayer(
      options: CreationOptions(uri: mp4TestURI, httpHeaders: [:]))
    let player = try #require(videoPlayerPlugin.playersByIdentifier[identifiers.playerId])

    var error: FlutterError?
    player.disposeWithError(&error)
    #expect(error == nil)
    #expect(videoPlayerPlugin.playersByIdentifier.count == 0)
  }

  @Test func bufferingStateFromPlayer() async throws {
    // TODO(stuartmorgan): Rewrite this test to use stubs, instead of running for 10
    // seconds with a real player and hoping to get buffer status updates.
    let realObjectFactory = FVPDefaultAVFactory()
    let videoPlayerPlugin = try createInitializedPlugin(avFactory: realObjectFactory)

    let identifiers = try videoPlayerPlugin.createTexturePlayer(
      options: CreationOptions(uri: mp4TestURI, httpHeaders: [:]))
    let player = try #require(videoPlayerPlugin.playersByIdentifier[identifiers.playerId])
    let avPlayer = player.player
    avPlayer.play()

    let eventSink: FlutterEventSink = { event in
      guard let event = event as? [String: Any], let eventType = event["event"] as? String else {
        return
      }
      if eventType == "bufferingEnd" {
        #expect(avPlayer.currentItem!.isPlaybackLikelyToKeepUp)
      }
      if eventType == "bufferingStart" {
        #expect(!avPlayer.currentItem!.isPlaybackLikelyToKeepUp)
      }
    }
    (player.eventListener as? FlutterStreamHandler)?.onListen(
      withArguments: nil, eventSink: eventSink)

    // Load for a while to let some buffer events happen.
    try await Task.sleep(nanoseconds: 10 * 1_000_000_000)
  }

  private func durationApproximatelyEquals(_ actual: Int64, _ expected: Int64, tolerance: Int64)
    -> Bool
  {
    return abs(actual - expected) < tolerance
  }

  @Test func videoControls() async throws {
    let eventListener = try await sanityTestURI(mp4TestURI)
    #expect(eventListener.initializationSize.height == 720)
    #expect(eventListener.initializationSize.width == 1280)
    #expect(durationApproximatelyEquals(eventListener.initializationDuration, 4000, tolerance: 200))
  }

  @Test func audioControls() async throws {
    let eventListener = try await sanityTestURI(mp3AudioTestURI)
    #expect(eventListener.initializationSize.height == 0)
    #expect(eventListener.initializationSize.width == 0)
    #expect(durationApproximatelyEquals(eventListener.initializationDuration, 5400, tolerance: 200))
  }

  @Test func hLSControls() async throws {
    let eventListener = try await sanityTestURI(hlsTestURI)
    #expect(eventListener.initializationSize.height == 720)
    #expect(eventListener.initializationSize.width == 1280)
    #expect(durationApproximatelyEquals(eventListener.initializationDuration, 4000, tolerance: 200))
  }

  @Test(.disabled("Flaky"), .bug("https://github.com/flutter/flutter/issues/164381"))
  func audioOnlyHLSControls() async throws {
    let eventListener = try await sanityTestURI(hlsAudioTestURI)
    #expect(eventListener.initializationSize.height == 0)
    #expect(eventListener.initializationSize.width == 0)
    #expect(durationApproximatelyEquals(eventListener.initializationDuration, 4000, tolerance: 200))
  }

  #if os(iOS)
    @Test func transformFixOrientationUp() {
      let size = CGSize(width: 800, height: 600)
      let naturalTransform = CGAffineTransform.identity
      let t = FVPGetStandardizedTrackTransform(naturalTransform, size)
      #expect(t.tx == 0)
      #expect(t.ty == 0)
    }

    @Test func transformFixOrientationDown() {
      let size = CGSize(width: 800, height: 600)
      let naturalTransform = CGAffineTransform(a: -1, b: 0, c: 0, d: -1, tx: 0, ty: 0)
      let t = FVPGetStandardizedTrackTransform(naturalTransform, size)
      #expect(t.tx == size.width)
      #expect(t.ty == size.height)
    }

    @Test func transformFixOrientationLeft() {
      let size = CGSize(width: 800, height: 600)
      let naturalTransform = CGAffineTransform(a: 0, b: -1, c: 1, d: 0, tx: 0, ty: 0)
      let t = FVPGetStandardizedTrackTransform(naturalTransform, size)
      #expect(t.tx == 0)
      #expect(t.ty == size.width)
    }

    @Test func transformFixOrientationRight() {
      let size = CGSize(width: 800, height: 600)
      let naturalTransform = CGAffineTransform(a: 0, b: 1, c: -1, d: 0, tx: 0, ty: 0)
      let t = FVPGetStandardizedTrackTransform(naturalTransform, size)
      #expect(t.tx == size.height)
      #expect(t.ty == 0)
    }

    @Test func transformFixOrientationUpMirrored() {
      let size = CGSize(width: 800, height: 600)
      let naturalTransform = CGAffineTransform(a: -1, b: 0, c: 0, d: 1, tx: 0, ty: 0)
      let t = FVPGetStandardizedTrackTransform(naturalTransform, size)
      #expect(t.tx == size.width)
      #expect(t.ty == 0)
    }

    @Test func transformFixOrientationDownMirrored() {
      let size = CGSize(width: 800, height: 600)
      let naturalTransform = CGAffineTransform(a: 1, b: 0, c: 0, d: -1, tx: 0, ty: 0)
      let t = FVPGetStandardizedTrackTransform(naturalTransform, size)
      #expect(t.tx == 0)
      #expect(t.ty == size.height)
    }

    @Test func transformFixOrientationLeftMirrored() {
      let size = CGSize(width: 800, height: 600)
      let naturalTransform = CGAffineTransform(a: 0, b: -1, c: -1, d: 0, tx: 0, ty: 0)
      let t = FVPGetStandardizedTrackTransform(naturalTransform, size)
      #expect(t.tx == size.height)
      #expect(t.ty == size.width)
    }

    @Test func transformFixOrientationRightMirrored() {
      let size = CGSize(width: 800, height: 600)
      let naturalTransform = CGAffineTransform(a: 0, b: 1, c: 1, d: 0, tx: 0, ty: 0)
      let t = FVPGetStandardizedTrackTransform(naturalTransform, size)
      #expect(t.tx == 0)
      #expect(t.ty == 0)
    }
  #endif

  @Test func seekToleranceWhenNotSeekingToEnd() async {
    let inspectableAVPlayer = InspectableAVPlayer()
    let stubAVFactory = StubFVPAVFactory(player: inspectableAVPlayer)
    let player = FVPVideoPlayer(
      playerItem: StubPlayerItem(),
      avFactory: stubAVFactory,
      viewProvider: StubViewProvider())
    let listener = StubEventListener()
    player.eventListener = listener

    await asyncSeekTo(player: player, time: 1234)

    #expect(inspectableAVPlayer.beforeTolerance?.intValue == 0)
    #expect(inspectableAVPlayer.afterTolerance?.intValue == 0)
  }

  @Test func seekToleranceWhenSeekingToEnd() async {
    let inspectableAVPlayer = InspectableAVPlayer()
    let stubAVFactory = StubFVPAVFactory(player: inspectableAVPlayer)
    let player = FVPVideoPlayer(
      playerItem: StubPlayerItem(),
      avFactory: stubAVFactory,
      viewProvider: StubViewProvider())
    let listener = StubEventListener()
    player.eventListener = listener
    // The stub player has no item, so its current time and duration are both 0. A paused player
    // skips a seek to its current time; a playing one seeks.
    var error: FlutterError?
    player.playWithError(&error)
    #expect(error == nil)

    await asyncSeekTo(player: player, time: 0)

    #expect((inspectableAVPlayer.beforeTolerance?.intValue ?? 0) > 0)
    #expect((inspectableAVPlayer.afterTolerance?.intValue ?? 0) > 0)
  }

  @Test func seekToCurrentTimeWhilePausedIsSkipped() async {
    let inspectableAVPlayer = InspectableAVPlayer()
    let stubAVFactory = StubFVPAVFactory(player: inspectableAVPlayer)
    let player = FVPVideoPlayer(
      playerItem: StubPlayerItem(),
      avFactory: stubAVFactory,
      viewProvider: StubViewProvider())
    let listener = StubEventListener()
    player.eventListener = listener

    await asyncSeekTo(player: player, time: 0)

    #expect(!inspectableAVPlayer.lastSeekTime.isValid)

    await asyncSeekTo(player: player, time: 1234)

    #expect(inspectableAVPlayer.lastSeekTime == CMTimeMake(value: 1234, timescale: 1000))
  }

  @Test func playingFeedVideoBuffersLittleAtTheStartAndTenSecondsAfterIt() async throws {
    let factory = FVPDefaultAVFactory()
    let player = FVPVideoPlayer(
      playerItem: playerItem(with: try #require(URL(string: mp4TestURI)), factory: factory),
      avFactory: factory,
      viewProvider: StubViewProvider())
    let item = try #require(player.player.currentItem)
    player.configureBuffering(
      preloadForwardBufferDuration: 2, automaticallyWaitsToMinimizeStalling: true)
    // While it loads, the least: it is ready once that much is buffered.
    #expect(item.preferredForwardBufferDuration == 1)

    let listener = StubEventListener()
    await withCheckedContinuation { continuation in
      listener.onInitialized = { continuation.resume() }
      player.eventListener = listener
    }
    #expect(item.preferredForwardBufferDuration == 2)

    var error: FlutterError?
    player.playWithError(&error)
    #expect(item.preferredForwardBufferDuration == 4)
    try await Task.sleep(nanoseconds: 2_300_000_000)
    #expect(item.preferredForwardBufferDuration == 10)

    player.pauseWithError(&error)
    #expect(item.preferredForwardBufferDuration == 2)
    player.playWithError(&error)
    #expect(item.preferredForwardBufferDuration == 4)
  }

  /// A reel of 4 s, ready and paused, that loads 1 s ahead while it is paused.
  private func pausedReel(
    _ uri: String = hlsTestURI, cacheManager: VideoPlayerCacheManager
  ) async throws -> (FVPVideoPlayer, AVPlayerItem, StubEventListener) {
    let item = AVPlayerItem(url: try #require(URL(string: uri)))
    let player = FVPVideoPlayer(
      playerItem: StubPlayerItem(),
      avFactory: StubFVPAVFactory(player: ExternalPlaybackPlayer(playerItem: item)),
      viewProvider: StubViewProvider())
    player.cacheManager = cacheManager
    player.configureBuffering(
      preloadForwardBufferDuration: 1, automaticallyWaitsToMinimizeStalling: true)
    let listener = StubEventListener()
    await withCheckedContinuation { continuation in
      listener.onInitialized = { continuation.resume() }
      player.eventListener = listener
    }
    return (player, item, listener)
  }

  /// AVPlayer loads to an end time and no further.
  @Test func onASlowConnectionAPausedReelEndsWhereItsPreloadDoes() async throws {
    let cacheManager = try await cacheManager(measuring: [5_000_000, 5_000_000])
    let (player, item, listener) = try await pausedReel(cacheManager: cacheManager)
    #expect(item.forwardPlaybackEndTime.seconds == 1)

    // It plays on past that.
    var error: FlutterError?
    player.playWithError(&error)
    #expect(!item.forwardPlaybackEndTime.isValid)
    try await waitUntil { item.currentTime().seconds > 1.3 }
    #expect(!listener.isCompleted)

    player.pauseWithError(&error)
    #expect(abs(item.forwardPlaybackEndTime.seconds - item.currentTime().seconds - 1) < 0.1)

    // Nor does it keep the end time once the connection is fast.
    for _ in 0..<3 { cacheManager.addThroughputSample(40_000_000) }
    player.pauseWithError(&error)
    #expect(!item.forwardPlaybackEndTime.isValid)
  }

  // An end time delays the next start and loads more, which only a slow connection is worth.
  @Test(arguments: [[], [5_000_000], [40_000_000, 40_000_000]])
  func onAnyOtherConnectionAPausedReelHasNoEndTime(samples: [Double]) async throws {
    let cacheManager = try await cacheManager(measuring: samples)
    let (player, item, _) = try await pausedReel(cacheManager: cacheManager)
    #expect(!item.forwardPlaybackEndTime.isValid)
    var error: FlutterError?
    player.playWithError(&error)
    try await waitUntil { item.currentTime().seconds > 0.3 }
    player.pauseWithError(&error)
    #expect(!item.forwardPlaybackEndTime.isValid)
    try await seek(player, to: 0)
    #expect(!item.forwardPlaybackEndTime.isValid)
  }

  @Test func aPausedReelThatLoadsOnEndsOnceTheConnectionIsSlow() async throws {
    let cacheManager = try await cacheManager(measuring: [5_000_000])
    let url = try #require(URL(string: "lowstart://127.0.0.1:9/a.m3u8"))
    let item = TwoRoundItem(asset: AVURLAsset(url: url), automaticallyLoadedAssetKeys: nil)
    let (player, _) = try pausedLowStart(at: 0, item: item, cacheManager: cacheManager)
    item.load(0...4)
    #expect(!item.forwardPlaybackEndTime.isValid)
    cacheManager.addThroughputSample(5_000_000)
    item.load(0...4.5)
    #expect(item.forwardPlaybackEndTime.seconds == 3)
    withExtendedLifetime(player) {}
  }

  @Test func aPausedReelIsSoughtPastItsPreload() async throws {
    let cacheManager = try await cacheManager(measuring: [5_000_000, 5_000_000])
    let (player, item, _) = try await pausedReel(cacheManager: cacheManager)
    try await seek(player, to: 3_200)
    #expect(item.currentTime().seconds == 3.2)
    try await seek(player, to: 1_800)
    #expect(item.forwardPlaybackEndTime.seconds == 2.8)

    // Played before the seek has ended, as a feed does.
    try await seek(player, to: 0) {
      var error: FlutterError?
      player.playWithError(&error)
    }
    #expect(!item.forwardPlaybackEndTime.isValid)
  }

  /// Fails if the seek never ends.
  private func seek(
    _ player: FVPVideoPlayer, to position: Int, meanwhile: () -> Void = {}
  ) async throws {
    var hasEnded = false
    player.seek(to: position) { _ in hasEnded = true }
    meanwhile()
    try await waitUntil { hasEnded }
  }

  /// With an end time at its own end it stood still for good.
  @Test func aReelPausedNearItsEndPlaysToIt() async throws {
    let cacheManager = try await cacheManager(measuring: [5_000_000, 5_000_000])
    let (player, item, listener) = try await pausedReel(cacheManager: cacheManager)
    try await seek(player, to: 3_200)
    #expect(!item.forwardPlaybackEndTime.isValid)
    try await Task.sleep(nanoseconds: 1_000_000_000)

    var error: FlutterError?
    player.playWithError(&error)
    try await waitUntil { listener.isCompleted }
  }

  /// With an end time it went back to its start.
  @Test func aPausedReelThatIsAFileStaysWhereItIs() async throws {
    let cacheManager = try await cacheManager(measuring: [5_000_000, 5_000_000])
    let (player, item, _) = try await pausedReel(mp4TestURI, cacheManager: cacheManager)
    var error: FlutterError?
    player.playWithError(&error)
    try await waitUntil { item.currentTime().seconds > 1 }
    player.pauseWithError(&error)
    try await Task.sleep(nanoseconds: 300_000_000)
    #expect(item.currentTime().seconds > 1)
  }

  /// The receiver's remote can play it, which the plugin hears of only afterwards.
  @Test func aPausedReelOnAnAirPlayReceiverHasNoEndTime() async throws {
    let cacheManager = try await cacheManager(measuring: [5_000_000, 5_000_000])
    let (player, item, _) = try await pausedReel(cacheManager: cacheManager)
    let avPlayer = try #require(player.player as? ExternalPlaybackPlayer)
    avPlayer.startExternalPlayback()
    await withCheckedContinuation { continuation in
      DispatchQueue.main.async { continuation.resume() }
    }
    #expect(!item.forwardPlaybackEndTime.isValid)
  }

  // Stories, ads, chats and the live stream never start low.
  @Test(arguments: [true, false])
  func onlyAVideoThatMayStartLowKnowsTheConnection(startsLow: Bool) throws {
    let plugin = try createInitializedPlugin()
    let identifiers = try plugin.createTexturePlayer(
      options: CreationOptions(
        uri: hlsTestURI, httpHeaders: [:],
        bufferOptions: BufferOptionsMessage(
          preferredForwardBufferDuration: 3,
          canUseNetworkResourcesForLiveStreamingWhilePaused: true,
          automaticallyWaitsToMinimizeStalling: true, startsLowOnSlowConnection: startsLow)))
    let player = try #require(plugin.playersByIdentifier[identifiers.playerId])
    #expect((player.cacheManager != nil) == startsLow)
  }

  @Test func stalledFeedVideoGoesOnWithTwoSeconds() async throws {
    let item = AVPlayerItem(url: try #require(URL(string: mp4TestURI)))
    let player = FVPVideoPlayer(
      playerItem: StubPlayerItem(),
      avFactory: StubFVPAVFactory(player: AVPlayer(playerItem: item)),
      viewProvider: StubViewProvider())
    player.eventListener = StubEventListener()
    player.configureBuffering(
      preloadForwardBufferDuration: 3, automaticallyWaitsToMinimizeStalling: true)
    var error: FlutterError?
    player.playWithError(&error)

    NotificationCenter.default.post(name: .AVPlayerItemPlaybackStalled, object: item)
    await withCheckedContinuation { continuation in
      DispatchQueue.main.async { continuation.resume() }
    }

    #expect(item.preferredForwardBufferDuration == 2)
  }

  /// On a slow connection, after a network break. It did not stall, as it had never played.
  @Test func feedVideoThatWaitsFromItsStartGoesOnWithTwoSeconds() async throws {
    let item = ItemWithoutLoadedRanges(url: try #require(URL(string: mp4TestURI)))
    let player = FVPVideoPlayer(
      playerItem: StubPlayerItem(),
      avFactory: StubFVPAVFactory(
        player: PlayerInState(.waitingToPlayAtSpecifiedRate, playerItem: item)),
      viewProvider: StubViewProvider())
    player.configureBuffering(
      preloadForwardBufferDuration: 3, automaticallyWaitsToMinimizeStalling: true)
    await withCheckedContinuation { continuation in
      player.eventListener = StubEventListener(onInitialized: { continuation.resume() })
    }
    var error: FlutterError?
    player.playWithError(&error)
    try await Task.sleep(nanoseconds: 2_300_000_000)
    #expect(item.preferredForwardBufferDuration == 2)

    // It has data, and loads as far ahead as every playing video.
    item.willChangeValue(forKey: "playbackLikelyToKeepUp")
    item.keepsUp = true
    item.didChangeValue(forKey: "playbackLikelyToKeepUp")
    #expect(item.preferredForwardBufferDuration == 4)
    try await Task.sleep(nanoseconds: 2_300_000_000)
    #expect(item.preferredForwardBufferDuration == 10)
  }

  /// One waits for something else than data, and no new data would take the 2 s back. One plays.
  @Test(arguments: [
    (AVPlayer.TimeControlStatus.waitingToPlayAtSpecifiedRate, true), (.playing, false),
  ])
  func otherFeedVideosBufferTenSecondsAfterTheStart(
    state: AVPlayer.TimeControlStatus, keepsUp: Bool
  ) async throws {
    let item = ItemWithoutLoadedRanges(url: try #require(URL(string: mp4TestURI)))
    item.keepsUp = keepsUp
    let player = FVPVideoPlayer(
      playerItem: StubPlayerItem(),
      avFactory: StubFVPAVFactory(player: PlayerInState(state, playerItem: item)),
      viewProvider: StubViewProvider())
    player.configureBuffering(
      preloadForwardBufferDuration: 3, automaticallyWaitsToMinimizeStalling: true)
    await withCheckedContinuation { continuation in
      player.eventListener = StubEventListener(onInitialized: { continuation.resume() })
    }
    var error: FlutterError?
    player.playWithError(&error)
    try await Task.sleep(nanoseconds: 2_300_000_000)
    #expect(item.preferredForwardBufferDuration == 10)
  }

  @Test func loadedFeedVideoStartsAtASetMoment() async throws {
    let item = AVPlayerItem(url: try #require(URL(string: mp4TestURI)))
    let avPlayer = TimedStartPlayer(playerItem: item)
    let player = FVPVideoPlayer(
      playerItem: StubPlayerItem(),
      avFactory: StubFVPAVFactory(player: avPlayer),
      viewProvider: StubViewProvider())
    player.configureBuffering(
      preloadForwardBufferDuration: 2, automaticallyWaitsToMinimizeStalling: true)
    await withCheckedContinuation { continuation in
      player.eventListener = StubEventListener(onInitialized: { continuation.resume() })
    }
    try await waitUntil { (item.loadedTimeRanges.first?.timeRangeValue.duration.seconds ?? 0) > 1 }

    var error: FlutterError?
    player.playWithError(&error)
    // As Dart does after each play: it must not start the video anew.
    player.setPlaybackSpeed(1, error: &error)
    #expect(avPlayer.timedStarts == [1])
    #expect(avPlayer.automaticallyWaitsToMinimizeStalling)
    try await waitUntil { avPlayer.currentTime().seconds > 0.2 }

    // The video is not at its new place yet.
    player.pauseWithError(&error)
    player.seek(to: 1000) { _ in }
    player.playWithError(&error)
    #expect(avPlayer.timedStarts == [1])
    try await waitUntil { avPlayer.currentTime().seconds > 1.2 }

    player.pauseWithError(&error)
    player.playWithError(&error)
    #expect(avPlayer.timedStarts == [1, 1])
  }

  @Test func mutedFeedVideoThatJustBecameReadyStartsAtASetMoment() async throws {
    let item = ItemWithoutLoadedRanges(url: try #require(URL(string: mp4TestURI)))
    let avPlayer = TimedStartPlayer(playerItem: item)
    let player = FVPVideoPlayer(
      playerItem: StubPlayerItem(),
      avFactory: StubFVPAVFactory(player: avPlayer),
      viewProvider: StubViewProvider())
    player.configureBuffering(
      preloadForwardBufferDuration: 2, automaticallyWaitsToMinimizeStalling: true)
    await withCheckedContinuation { continuation in
      player.eventListener = StubEventListener(onInitialized: { continuation.resume() })
    }

    var error: FlutterError?
    player.setVolume(0, error: &error)
    player.playWithError(&error)
    #expect(avPlayer.timedStarts.isEmpty)
    player.pauseWithError(&error)

    // With its sound on, the first moment of the sound would be missing.
    item.keepsUp = true
    player.setVolume(1, error: &error)
    player.playWithError(&error)
    #expect(avPlayer.timedStarts.isEmpty)
    player.pauseWithError(&error)

    player.setVolume(0, error: &error)
    player.playWithError(&error)
    #expect(avPlayer.timedStarts == [1])
  }

  @Test func setPreventsDisplaySleepDuringVideoPlayback() {
    let stubAVFactory = StubFVPAVFactory(player: AVPlayer())
    let player = FVPVideoPlayer(
      playerItem: StubPlayerItem(),
      avFactory: stubAVFactory,
      viewProvider: StubViewProvider())
    let listener = StubEventListener()
    player.eventListener = listener

    var error: FlutterError?
    // The setter should update the underlying AVPlayer in both directions.
    player.setPreventsDisplaySleepDuringVideoPlayback(false, error: &error)
    #expect(error == nil)
    #expect(player.player.preventsDisplaySleepDuringVideoPlayback == false)

    player.setPreventsDisplaySleepDuringVideoPlayback(true, error: &error)
    #expect(error == nil)
    #expect(player.player.preventsDisplaySleepDuringVideoPlayback == true)
  }

  #if os(iOS)
    @Test func externalPlaybackIsEnabledForAirPlay() {
      let stubAVFactory = StubFVPAVFactory(player: AVPlayer())
      let player = FVPVideoPlayer(
        playerItem: StubPlayerItem(),
        avFactory: stubAVFactory,
        viewProvider: StubViewProvider())

      // usesExternalPlaybackWhileExternalScreenIsActive defaults to NO, which
      // keeps the video on the device whenever an external screen is active. An
      // AirPlay route then moves only the audio, and the receiver shows a
      // mirrored screen rather than playing the stream itself.
      #expect(player.player.allowsExternalPlayback == true)
      #expect(player.player.usesExternalPlaybackWhileExternalScreenIsActive == true)
    }

    // An AirPlay receiver loads the video itself, which it can't from the cache server on 127.0.0.1.
    @Test func cachedVideoGoesOnFromTheInternetOnAnAirPlayReceiver() async throws {
      let url = try #require(URL(string: hlsTestURI))
      let cacheManager = VideoPlayerCacheManager()
      cacheManager.setEnableCache(
        true, cacheDirectory: NSTemporaryDirectory(), maxCacheBytes: 1 << 20, maxFileBytes: 1 << 20)
      VideoPlayerCacheManager.cacheServerStartQueue.sync {}
      let cachedURL = cacheManager.resolvedURL(for: url)
      #expect(cachedURL.host == "127.0.0.1")

      let avPlayer = ExternalPlaybackPlayer(playerItem: AVPlayerItem(url: cachedURL))
      let output = TestPixelBufferSource()
      let player = FVPVideoPlayer(
        playerItem: StubPlayerItem(),
        avFactory: StubFVPAVFactory(player: avPlayer, pixelBufferSource: output),
        viewProvider: StubViewProvider())
      await withCheckedContinuation { continuation in
        player.eventListener = StubEventListener(onInitialized: { continuation.resume() })
      }
      await withCheckedContinuation { continuation in
        player.seek(to: 1500) { _ in continuation.resume() }
      }
      var error: FlutterError?
      player.playWithError(&error)

      avPlayer.startExternalPlayback()
      await withCheckedContinuation { continuation in
        DispatchQueue.main.async { continuation.resume() }
      }

      let item = try #require(avPlayer.currentItem)
      #expect((item.asset as? AVURLAsset)?.url == url)
      #expect(item.outputs == [output.videoOutput])
      // It goes on where it was.
      for _ in 0..<100 where avPlayer.currentTime().seconds < 1.8 {
        try await Task.sleep(nanoseconds: 100_000_000)
        #expect(avPlayer.currentTime().seconds >= 1.5)
      }
      #expect(avPlayer.currentTime().seconds >= 1.8)
      #expect(avPlayer.currentItem === item)

      player.disposeWithError(&error)
    }
  #endif

  /// Sanity checks a video player playing the given URL with the actual AVPlayer. This is essentially
  /// a mini integration test of the player component.
  ///
  /// Returns the stub event listener to allow tests to inspect the call state.
  func sanityTestURI(_ testURI: String) async throws -> StubEventListener {
    let realObjectFactory = FVPDefaultAVFactory()
    let testURL = try #require(URL(string: testURI))
    let player = FVPVideoPlayer(
      playerItem: playerItem(with: testURL, factory: realObjectFactory),
      avFactory: realObjectFactory,
      viewProvider: StubViewProvider())

    let listener = StubEventListener()
    await withCheckedContinuation { continuation in
      listener.onInitialized = { continuation.resume() }
      player.eventListener = listener
    }

    // Starts paused.
    let avPlayer = player.player
    #expect(avPlayer.rate == 0)
    #expect(avPlayer.volume == 1)
    #expect(avPlayer.timeControlStatus == .paused)

    // Change playback speed.
    var error: FlutterError?
    player.setPlaybackSpeed(2, error: &error)
    #expect(error == nil)
    player.playWithError(&error)
    #expect(error == nil)
    #expect(avPlayer.rate == 2)
    #expect(avPlayer.timeControlStatus == .waitingToPlayAtSpecifiedRate)

    // Volume
    player.setVolume(0.1, error: &error)
    #expect(error == nil)
    #expect(avPlayer.volume == 0.1)

    return listener
  }

  // Checks whether [AVPlayer rate] KVO observations are correctly detached.
  // - https://github.com/flutter/flutter/issues/124937
  //
  // Failing to de-register results in a crash in [AVPlayer willChangeValueForKey:].
  @Test func doesNotCrashOnRateObservationAfterDisposal() async throws {
    let realObjectFactory = FVPDefaultAVFactory()

    var avPlayer: AVPlayer? = nil
    weak var weakPlayer: FVPVideoPlayer? = nil

    // Autoreleasepool is needed to simulate conditions of FVPVideoPlayer deallocation.
    try autoreleasepool {
      let videoPlayerPlugin = try createInitializedPlugin(avFactory: realObjectFactory)

      var error: FlutterError?
      let identifiers = try videoPlayerPlugin.createTexturePlayer(
        options: CreationOptions(uri: mp4TestURI, httpHeaders: [:]))

      let player = try #require(videoPlayerPlugin.playersByIdentifier[identifiers.playerId])
      weakPlayer = player
      avPlayer = player.player

      player.disposeWithError(&error)
      #expect(error == nil)
    }

    // Wait for the weak pointer to be invalidated, indicating that the player has been deallocated.
    let checkInterval = 0.1
    let maxTries = Int64(30 / checkInterval)
    for _ in 1...maxTries {
      if weakPlayer == nil {
        break
      }
      try await Task.sleep(nanoseconds: UInt64(checkInterval * 1_000_000_000))
    }

    await MainActor.run {
      avPlayer?.willChangeValue(forKey: "rate")
      avPlayer?.didChangeValue(forKey: "rate")
    }
    // No assertions needed. Lack of crash is a success.
  }

  // During the hot reload:
  //  1. `[FVPVideoPlayer onTextureUnregistered:]` gets called.
  //  2. `[FVPVideoPlayerPlugin initialize:]` gets called.
  //
  // Both of these methods dispatch [FVPVideoPlayer dispose] on the main thread
  // leading to a possible crash when de-registering observers twice.
  @Test func hotReloadDoesNotCrash() async throws {
    weak var weakPlayer: FVPVideoPlayer? = nil

    // Autoreleasepool is needed to simulate conditions of FVPVideoPlayer deallocation.
    try autoreleasepool {
      let videoPlayerPlugin = try createInitializedPlugin(avFactory: StubFVPAVFactory())

      let identifiers = try videoPlayerPlugin.createTexturePlayer(
        options: CreationOptions(uri: mp4TestURI, httpHeaders: [:]))

      let player =
        videoPlayerPlugin.playersByIdentifier[identifiers.playerId] as! FVPTextureBasedVideoPlayer
      weakPlayer = player

      player.onTextureUnregistered(StubTexture())

      try videoPlayerPlugin.initialize()
    }

    // Wait for the weak pointer to be invalidated, indicating that the player has been deallocated.
    let checkInterval = 0.1
    let maxTries = Int64(30 / checkInterval)
    for _ in 1...maxTries {
      if weakPlayer == nil {
        break
      }
      try await Task.sleep(nanoseconds: UInt64(checkInterval * 1_000_000_000))
    }
    // No assertions needed. Lack of crash is a success.
  }

  // A CADisplayLink holds its target, and so its callback. The callback must not keep the frame
  // updater alive: the updater owns the display link, and the pair then outlived every player,
  // one display link left in the main run loop per video ever created.
  @Test func displayLinkIsReleasedWithItsPlayer() async throws {
    let factory = CallbackHoldingDisplayLinkFactory()
    weak var weakPlayer: FVPVideoPlayer? = nil
    try autoreleasepool {
      let videoPlayerPlugin = try createInitializedPlugin(
        avFactory: StubFVPAVFactory(), displayLinkFactory: factory)
      let identifiers = try videoPlayerPlugin.createTexturePlayer(
        options: CreationOptions(uri: mp4TestURI, httpHeaders: [:]))
      weakPlayer = videoPlayerPlugin.playersByIdentifier[identifiers.playerId]
      #expect(factory.lastDisplayLink != nil)
      // Disposes every player and forgets them.
      try videoPlayerPlugin.initialize()
    }

    let checkInterval = 0.1
    for _ in 1...Int64(10 / checkInterval) {
      if weakPlayer == nil && factory.lastDisplayLink == nil {
        break
      }
      try await Task.sleep(nanoseconds: UInt64(checkInterval * 1_000_000_000))
    }
    #expect(weakPlayer == nil)
    #expect(factory.lastDisplayLink == nil)
  }

  @Test func failedToLoadVideoEventShouldBeAlwaysSent() async throws {
    // Use real objects to test a real failure flow.
    let realObjectFactory = FVPDefaultAVFactory()
    let videoPlayerPlugin = try createInitializedPlugin(avFactory: realObjectFactory)

    // Provide a URI that is a valid URI, but not a video, to trigger a failure inside AVPlayer.
    let identifiers = try videoPlayerPlugin.createTexturePlayer(
      options: CreationOptions(uri: "https://flutter.dev", httpHeaders: [:]))
    let player = try #require(videoPlayerPlugin.playersByIdentifier[identifiers.playerId])

    await withCheckedContinuation { continuation in
      // TODO(stuartmorgan): Update this test to instead use a mock listener, and add separate unit
      // tests of FVPEventBridge.
      let eventSink: FlutterEventSink = { event in
        if event is FlutterError {
          continuation.resume()
        }
      }
      (player.eventListener as? FlutterStreamHandler)?.onListen(
        withArguments: nil, eventSink: eventSink)
    }
  }

  @Test func updatePlayingStateShouldNotResetRate() async throws {
    let realObjectFactory = FVPDefaultAVFactory()
    let testURL = try #require(URL(string: mp4TestURI))
    let player = FVPVideoPlayer(
      playerItem: playerItem(with: testURL, factory: realObjectFactory),
      avFactory: realObjectFactory,
      viewProvider: StubViewProvider())

    await withCheckedContinuation { continuation in
      let listener = StubEventListener(onInitialized: { continuation.resume() })
      player.eventListener = listener
    }

    var error: FlutterError?
    player.setPlaybackSpeed(2, error: &error)
    #expect(error == nil)
    player.playWithError(&error)
    #expect(error == nil)
    #expect(player.player.rate == 2)
  }

  @Test func playerShouldNotDropEverySecondFrame() throws {
    let textureRegistry = TestTextureRegistry()
    let stubDisplayLinkFactory = StubFVPDisplayLinkFactory()
    let mockVideoOutput = TestPixelBufferSource()
    let videoPlayerPlugin = try createInitializedPlugin(
      avFactory: StubFVPAVFactory(pixelBufferSource: mockVideoOutput),
      displayLinkFactory: stubDisplayLinkFactory,
      textureRegistry: textureRegistry)

    let identifiers = try videoPlayerPlugin.createTexturePlayer(
      options: CreationOptions(uri: mp4TestURI, httpHeaders: [:]))
    let playerIdentifier = identifiers.playerId
    let player =
      videoPlayerPlugin.playersByIdentifier[playerIdentifier] as! FVPTextureBasedVideoPlayer

    func addFrame() {
      var bufferRef: CVPixelBuffer?
      CVPixelBufferCreate(nil, 1, 1, kCVPixelFormatType_32BGRA, nil, &bufferRef)
      mockVideoOutput.pixelBuffer = bufferRef
    }

    addFrame()
    stubDisplayLinkFactory.fireDisplayLink?()
    player.copyPixelBuffer()
    #expect(textureRegistry.textureFrameAvailableCount == 1)

    addFrame()
    stubDisplayLinkFactory.fireDisplayLink?()
    player.copyPixelBuffer()
    #expect(textureRegistry.textureFrameAvailableCount == 2)
  }

  @Test func drawsAreAskedForOnlyForNewFrames() throws {
    let textureRegistry = TestTextureRegistry()
    let stubDisplayLinkFactory = StubFVPDisplayLinkFactory()
    let mockVideoOutput = TestPixelBufferSource()
    let videoPlayerPlugin = try createInitializedPlugin(
      avFactory: StubFVPAVFactory(pixelBufferSource: mockVideoOutput),
      displayLinkFactory: stubDisplayLinkFactory,
      textureRegistry: textureRegistry)

    let identifiers = try videoPlayerPlugin.createTexturePlayer(
      options: CreationOptions(uri: mp4TestURI, httpHeaders: [:]))
    let player =
      videoPlayerPlugin.playersByIdentifier[identifiers.playerId] as! FVPTextureBasedVideoPlayer

    // No frame yet.
    stubDisplayLinkFactory.fireDisplayLink?()
    #expect(textureRegistry.textureFrameAvailableCount == 0)

    // Asked for once until it is drawn.
    var bufferRef: CVPixelBuffer?
    CVPixelBufferCreate(nil, 1, 1, kCVPixelFormatType_32BGRA, nil, &bufferRef)
    mockVideoOutput.pixelBuffer = bufferRef
    stubDisplayLinkFactory.fireDisplayLink?()
    stubDisplayLinkFactory.fireDisplayLink?()
    #expect(textureRegistry.textureFrameAvailableCount == 1)

    // The refresh after the draw shows the same frame.
    player.copyPixelBuffer()
    stubDisplayLinkFactory.fireDisplayLink?()
    #expect(textureRegistry.textureFrameAvailableCount == 1)
  }

  // Nobody draws a video that waits off screen. The engine keeps in mind that it has a new frame.
  @Test func aWaitingVideoAsksForOneDrawOfItsPicture() async throws {
    let textureRegistry = TestTextureRegistry()
    let stubDisplayLinkFactory = StubFVPDisplayLinkFactory()
    let displayLink = stubDisplayLinkFactory.displayLink
    let mockVideoOutput = TestPixelBufferSource()
    let videoPlayerPlugin = try createInitializedPlugin(
      avFactory: StubFVPAVFactory(pixelBufferSource: mockVideoOutput),
      displayLinkFactory: stubDisplayLinkFactory,
      textureRegistry: textureRegistry)
    let identifiers = try videoPlayerPlugin.createTexturePlayer(
      options: CreationOptions(uri: mp4TestURI, httpHeaders: [:]))
    let player =
      videoPlayerPlugin.playersByIdentifier[identifiers.playerId] as! FVPTextureBasedVideoPlayer

    func refreshWithNewPicture() -> CVPixelBuffer? {
      var bufferRef: CVPixelBuffer?
      CVPixelBufferCreate(nil, 1, 1, kCVPixelFormatType_32BGRA, nil, &bufferRef)
      mockVideoOutput.pixelBuffer = bufferRef
      stubDisplayLinkFactory.fireDisplayLink?()
      return bufferRef
    }

    // However late its picture comes.
    stubDisplayLinkFactory.fireDisplayLink?()
    #expect(displayLink.running)
    let firstPicture = refreshWithNewPicture()
    #expect(textureRegistry.textureFrameAvailableCount == 1)
    #expect(!displayLink.running)

    // Its page comes on screen.
    #expect(player.copyPixelBuffer()?.takeRetainedValue() === firstPicture)

    await asyncSeekTo(player: player, time: 1234)
    #expect(displayLink.running)
    let soughtPicture = refreshWithNewPicture()
    #expect(textureRegistry.textureFrameAvailableCount == 2)
    #expect(!displayLink.running)
    #expect(player.copyPixelBuffer()?.takeRetainedValue() === soughtPicture)

    var error: FlutterError?
    player.playWithError(&error)
    #expect(error == nil)
    _ = refreshWithNewPicture()
    #expect(textureRegistry.textureFrameAvailableCount == 3)
    #expect(displayLink.running)
  }

  @Test func videoOutputIsAddedWhenAVPlayerIsInitialized() async throws {
    let realObjectFactory = FVPDefaultAVFactory()
    let videoPlayerPlugin = try createInitializedPlugin(avFactory: realObjectFactory)

    let identifiers = try videoPlayerPlugin.createTexturePlayer(
      options: CreationOptions(uri: mp4TestURI, httpHeaders: [:]))
    let player = try #require(videoPlayerPlugin.playersByIdentifier[identifiers.playerId])

    let listener = StubEventListener()
    await withCheckedContinuation { continuation in
      listener.onInitialized = { continuation.resume() }
      player.eventListener = listener
    }

    let item = try #require(player.player.currentItem)
    // Video output is added as soon as the status becomes ready to play.
    #expect(item.outputs.count == 1)
  }

  #if os(iOS)
    @Test func videoPlayerShouldNotOverwritePlayAndRecordNorDefaultToSpeaker() throws {
      let stubFactory = StubFVPAVFactory()
      let audioSession = TestAudioSession()
      stubFactory.audioSession = audioSession
      audioSession.category = .playAndRecord
      audioSession.categoryOptions = .defaultToSpeaker
      let videoPlayerPlugin = try createInitializedPlugin(avFactory: stubFactory)

      try videoPlayerPlugin.setMixWithOthers(true)
      videoPlayerPlugin.audioSessionQueue.sync {}
      #expect(audioSession.category == .playAndRecord)
      #expect(audioSession.categoryOptions.contains(.defaultToSpeaker))
      #expect(audioSession.categoryOptions.contains(.mixWithOthers))
    }

    @Test func setMixWithOthersShouldNoOpWhenNoChangesAreRequired() throws {
      let stubFactory = StubFVPAVFactory()
      let audioSession = TestAudioSession()
      stubFactory.audioSession = audioSession
      audioSession.category = .playAndRecord
      audioSession.categoryOptions = [.mixWithOthers, .defaultToSpeaker]
      let videoPlayerPlugin = try createInitializedPlugin(avFactory: stubFactory)

      try videoPlayerPlugin.setMixWithOthers(true)
      videoPlayerPlugin.audioSessionQueue.sync {}
      #expect(!audioSession.setCategoryCalled)
    }

    // The audio session calls are synchronous calls to the audio server; they must not run on the
    // caller's (main) thread, which Flutter draws on.
    @Test func setMixWithOthersDoesNotTouchTheSessionOnTheCallingThread() throws {
      let stubFactory = StubFVPAVFactory()
      let audioSession = TestAudioSession()
      stubFactory.audioSession = audioSession
      audioSession.category = .playback
      let videoPlayerPlugin = try createInitializedPlugin(avFactory: stubFactory)
      videoPlayerPlugin.audioSessionQueue.sync {}

      videoPlayerPlugin.audioSessionQueue.suspend()
      try videoPlayerPlugin.setMixWithOthers(true)
      #expect(!audioSession.categoryOptions.contains(.mixWithOthers))
      videoPlayerPlugin.audioSessionQueue.resume()
      videoPlayerPlugin.audioSessionQueue.sync {}
      #expect(audioSession.categoryOptions.contains(.mixWithOthers))
    }
  #endif

  // The cache server can deadlock while it cancels a prefetch, so the caller (the main thread) must
  // not wait for it.
  @Test func cancelPreloadDoesNotWaitForTheCacheServer() throws {
    let uri = hlsTestURI
    let task = BlockedPrefetchTask()
    let cacheManager = VideoPlayerCacheManager()
    cacheManager.setValue(
      NSMutableDictionary(object: task, forKey: uri as NSString), forKey: "prefetchTasksByURL")

    cacheManager.cancelPreload(forURL: uri)

    #expect(task.cancelStarted.wait(timeout: .now() + 5) == .success)
    #expect(!task.cancelledOnMainThread)
    task.unblock.signal()
  }

  @Test func aPlayerTakesOverFromThePreloadOfItsVideo() throws {
    let task = BlockedPrefetchTask()
    let otherTask = BlockedPrefetchTask()
    let cacheManager = VideoPlayerCacheManager()
    cacheManager.setValue(
      NSMutableDictionary(dictionary: [hlsTestURI: task, "https://example.com/b.m3u8": otherTask]),
      forKey: "prefetchTasksByURL")

    _ = cacheManager.resolvedURL(for: try #require(URL(string: hlsTestURI)))

    #expect(task.cancelStarted.wait(timeout: .now() + 5) == .success)
    #expect(otherTask.cancelStarted.wait(timeout: .now() + 0.2) == .timedOut)
    task.unblock.signal()
  }

  // The server's start waits for its listener without a time limit, so it must not run on the
  // caller (the main thread).
  @Test func cacheServerStartsOffTheCallingThread() throws {
    let url = try #require(URL(string: hlsTestURI))
    let startQueue = VideoPlayerCacheManager.cacheServerStartQueue
    startQueue.suspend()
    let cacheManager = VideoPlayerCacheManager()
    cacheManager.setEnableCache(
      true, cacheDirectory: NSTemporaryDirectory(), maxCacheBytes: 1 << 20, maxFileBytes: 1 << 20)

    // Until it listens, players and preloads skip the cache.
    #expect(cacheManager.resolvedURL(for: url) == url)
    var preloadCompleted = false
    cacheManager.preloadURL(hlsTestURI, segmentCount: 1, httpHeaders: [:], startsLow: false) { _ in
      preloadCompleted = true
    }
    #expect(preloadCompleted)

    startQueue.resume()
    startQueue.sync {}
    // Not on the Wi-Fi address, which goes away with the Wi-Fi.
    #expect(cacheManager.resolvedURL(for: url).host == "127.0.0.1")
  }

  // A player without cache options sends the default size, 1 GB.
  @Test func aPlayerWithoutTheCacheLeavesItsSize() async throws {
    let cacheManager = VideoPlayerCacheManager()
    let video = try #require(URL(string: hlsTestURI))
    let file = URL(fileURLWithPath: "/video.mp4")
    func cacheSize(enabled: Bool, gigabytes: Int64, use: () async -> Void) async -> UInt {
      cacheManager.setEnableCache(
        enabled, cacheDirectory: NSTemporaryDirectory(), maxCacheBytes: gigabytes << 30,
        maxFileBytes: 0)
      await use()
      VideoPlayerCacheManager.cacheServerStartQueue.sync {}
      return SJMediaCacheServer.shared().cacheMaxDiskSize >> 30
    }
    let playVideo = { _ = cacheManager.resolvedURL(for: video) }
    let playFile = { _ = cacheManager.resolvedURL(for: file) }

    #expect(await cacheSize(enabled: true, gigabytes: 3, use: playVideo) == 3)
    #expect(await cacheSize(enabled: false, gigabytes: 1, use: playFile) == 3)
    #expect(await cacheSize(enabled: false, gigabytes: 1, use: playVideo) == 3)
    // A bundled animation can ask for the cache, which takes no files.
    #expect(await cacheSize(enabled: true, gigabytes: 1, use: playFile) == 3)
    // A smaller size for cached videos counts, and a preload is enough for it.
    let size = await cacheSize(enabled: true, gigabytes: 2) {
      _ = await preload("http://127.0.0.1:9/a.m3u8", with: cacheManager, startsLow: false)
    }
    #expect(size == 2)
  }

  /// The requests that begin with `start` and in the time after it.
  private func requests(
    after start: (SJMediaCacheServer) async throws -> Void
  ) async throws -> [String] {
    let server = SJMediaCacheServer.shared()
    let handler = server.requestHandler
    defer { server.requestHandler = handler }
    let requests = LineLog()
    server.requestHandler = { request in
      let range = request.value(forHTTPHeaderField: "Range").map { " \($0)" } ?? ""
      requests.add((request.url?.path ?? "") + range)
      handler?(request)
    }
    try await start(server)
    try await Task.sleep(nanoseconds: 200_000_000)
    return requests.lines
  }

  /// The requests the cache manager begins itself when the cache server asks for the file at `path`.
  private func requestsBegun(by path: String) async throws -> [String] {
    let requests = try await requests { server in
      let request = NSMutableURLRequest(
        url: try #require(URL(string: "http://127.0.0.1:9\(path)")))
      server.requestHandler?(request)
    }
    return Array(requests.dropFirst())
  }

  @Test func theFilesOfAVideoAreAskedForTogether() async throws {
    let cacheManager = VideoPlayerCacheManager()
    VideoPlayerCacheManager.cacheServerStartQueue.sync {}

    let clipA = "/clips/clip-a"
    #expect(
      try await requestsBegun(by: "\(clipA)/clip-a.m3u8")
        == [
          "\(clipA)/720p/clip-a_720.m3u8", "\(clipA)/720p/clip-a_720_00001.ts",
          "\(clipA)/clip-a_720.m3u8", "\(clipA)/clip-a_720_00001.ts",
        ])
    #expect(try await requestsBegun(by: "\(clipA)/720p/clip-a_720.m3u8").isEmpty)
    #expect(try await requestsBegun(by: "\(clipA)/clip-a_720.m3u8").isEmpty)
    #expect(try await requestsBegun(by: "\(clipA)/clip-a_720_00001.ts").isEmpty)

    // Videos named otherwise say nothing about the next one.
    #expect(try await requestsBegun(by: "/clips/clip-a/index.m3u8").isEmpty)
    #expect(try await requestsBegun(by: "/clips/clip-a.m3u8").isEmpty)

    // Its playlist was elsewhere: the segment is asked for with it, and the next video's files are
    // looked for there and where the video before it had them.
    #expect(
      try await requestsBegun(by: "/clips/clip-b/540p/index.m3u8")
        == ["/clips/clip-b/540p/00001.ts"])
    let clipC = "/clips/clip-c"
    #expect(
      try await requestsBegun(by: "\(clipC)/clip-c.m3u8")
        == [
          "\(clipC)/540p/index.m3u8", "\(clipC)/540p/00001.ts",
          "\(clipC)/clip-c_720.m3u8", "\(clipC)/clip-c_720_00001.ts",
        ])
    withExtendedLifetime(cacheManager) {}
  }

  /// The paths of the five downloads of `clip` that `work` begins, sorted, once all have ended.
  private func downloadsEnded(
    of clip: String, during work: () async throws -> Void
  ) async throws -> [String] {
    let server = SJMediaCacheServer.shared()
    let handler = server.metricsHandler
    defer { server.metricsHandler = handler }
    let ended = LineLog()
    server.metricsHandler = { session, task, metrics in
      let path = task.originalRequest?.url?.path ?? ""
      if path.hasPrefix("\(clip)/") { ended.add(path) }
      handler?(session, task, metrics)
    }
    try await work()
    try await waitUntil { ended.lines.count >= 5 }
    return ended.lines.sorted()
  }

  private func listeningCacheManager() throws -> VideoPlayerCacheManager {
    let cacheManager = VideoPlayerCacheManager()
    cacheManager.setEnableCache(
      true, cacheDirectory: NSTemporaryDirectory(), maxCacheBytes: 0, maxFileBytes: 0)
    _ = cacheManager.resolvedURL(for: try #require(URL(string: hlsTestURI)))
    VideoPlayerCacheManager.cacheServerStartQueue.sync {}
    return cacheManager
  }

  @Test func aPreloadGoesOnWithTheDownloadsBegunAheadOfIt() async throws {
    let cacheManager = try listeningCacheManager()
    let clip = "/clips/clip-e"
    let segment = "\(clip)/720p/clip-e_720_00001.ts"
    // The files beside the master playlist get no answer: only their being dropped ends them.
    let origin = try StubServer(answers: [
      "\(clip)/clip-e.m3u8": (
        0.3, "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000\n720p/clip-e_720.m3u8\n"
      ),
      "\(clip)/720p/clip-e_720.m3u8": (
        0,
        "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nclip-e_720_00001.ts\n#EXT-X-ENDLIST\n"
      ),
      segment: (0.5, "segment"),
    ])
    let url = "http://127.0.0.1:\(origin.port)\(clip)/clip-e.m3u8"

    let ended = try await downloadsEnded(of: clip) {
      let error: Error? = await withCheckedContinuation { continuation in
        cacheManager.preloadURL(url, segmentCount: 1, httpHeaders: [:], startsLow: false) {
          continuation.resume(returning: $0)
        }
      }
      #expect(error == nil)
    }

    #expect(
      SJMediaCacheServer.shared().isFullyStoredAsset(for: try #require(URL(string: url))))
    let paths = [
      "\(clip)/720p/clip-e_720.m3u8", segment, "\(clip)/clip-e.m3u8", "\(clip)/clip-e_720.m3u8",
      "\(clip)/clip-e_720_00001.ts",
    ]
    #expect(origin.requestedPaths.lines.sorted() == paths)
    #expect(ended == paths)
  }

  @Test func theEngineOfABackgroundTaskUsesTheAppsCacheManager() throws {
    let app = try createInitializedPlugin()
    let backgroundTask = try createInitializedPlugin()
    #expect(app.cacheManager === backgroundTask.cacheManager)
  }

  /// The library restarts its server inside the server's lock. A new connection must not wait for
  /// that lock on the queue that reports the new listener ready.
  @Test func theCacheServerListensAgainAfterARestartThatMetAConnection() async throws {
    let accepted = LineLog()
    let server = try listeningServer(accepted: accepted)
    let port = server.port

    restart(server) {
      connect(to: port)
      Thread.sleep(forTimeInterval: 0.3)  // by then it is there
    }

    try await waitUntil {
      connect(to: port)
      return accepted.lines.count > 1
    }
    server.stop()
  }

  @Test func theCacheServerGivesUpOnAListenerThatDoesNotGetReady() async throws {
    let accepted = LineLog()
    let server = try listeningServer(accepted: accepted)
    // No address of this device: a listener there stays `waiting`.
    let address = try #require(
      class_getClassMethod(MCSNetworkUtils.self, #selector(MCSNetworkUtils.getLocalIPAddress)))
    let away: @convention(block) (AnyObject) -> NSString = { _ in "192.0.2.1" }
    let original = method_setImplementation(address, imp_implementationWithBlock(away))
    defer { method_setImplementation(address, original) }

    server.enableAirPlaySupport = true
    restart(server)
    try await Task.sleep(nanoseconds: 500_000_000)
    server.enableAirPlaySupport = false

    try await waitUntil {
      connect(to: server.port)
      return !accepted.lines.isEmpty
    }
    server.stop()
  }

  /// A server as the cache's.
  private func listeningServer(accepted: LineLog) throws -> MCTcpSocketServer {
    let server = MCTcpSocketServer()
    server.enableAirPlaySupport = false
    server.onConnect = { connection in
      accepted.add("connection")
      connection.close()
    }
    try #require(server.start())
    return server
  }

  /// Does what the library does when `server` no longer answers, after `work`, inside its lock.
  private func restart(_ server: MCTcpSocketServer, after work: @escaping () -> Void = {}) {
    Thread.detachNewThread {
      objc_sync_enter(server)
      work()
      _ = (server.value(forKey: "mPin") as AnyObject).perform(Selector(("stop")))
      (server.value(forKey: "mListener") as? any OS_nw_listener).map(nw_listener_cancel)
      server.perform(Selector(("_restartServer")))
      objc_sync_exit(server)
    }
  }

  /// AVPlayer asks so for what it lacks of a segment after a break.
  @Test func aRequestForTheRestOfASegmentGetsTheRest() async throws {
    let cacheManager = try listeningCacheManager()
    let clip = "/clips/clip-p"
    let origin = try StubServer(answers: [
      "\(clip)/clip-p.m3u8": (
        0, "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nclip-p_00001.ts\n#EXT-X-ENDLIST\n"
      ),
      "\(clip)/clip-p_00001.ts": (0, "segment"),
    ])
    let playlistURL = cacheManager.resolvedURL(
      for: try #require(URL(string: "http://127.0.0.1:\(origin.port)\(clip)/clip-p.m3u8")))
    let (playlist, _) = try await URLSession.shared.data(from: playlistURL)
    let address = try #require(
      String(decoding: playlist, as: UTF8.self).split(separator: "\n").first {
        !$0.hasPrefix("#")
      })
    var request = URLRequest(
      url: try #require(URL(string: String(address), relativeTo: playlistURL)))
    request.setValue("bytes=3-", forHTTPHeaderField: "Range")

    // Not stored yet, then stored.
    for _ in 0..<2 {
      let (rest, response) = try await URLSession.shared.data(for: request)
      #expect((response as? HTTPURLResponse)?.statusCode == 206)
      #expect(String(decoding: rest, as: UTF8.self) == "ment")
    }
  }

  @Test func noFileOfAStoredVideoStaysOpen() async throws {
    let cacheManager = try listeningCacheManager()
    let clip = "/clips/clip-o"
    let origin = try StubServer(answers: [
      "\(clip)/clip-o.m3u8": (
        0, "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000\n720p/clip-o_720.m3u8\n"
      ),
      "\(clip)/720p/clip-o_720.m3u8": (
        0,
        "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nclip-o_720_00001.ts\n#EXT-X-ENDLIST\n"
      ),
      "\(clip)/720p/clip-o_720_00001.ts": (0, "segment"),
    ])
    let url = "http://127.0.0.1:\(origin.port)\(clip)/clip-o.m3u8"
    let openBefore = openCacheFiles()

    let error: Error? = await withCheckedContinuation { continuation in
      cacheManager.preloadURL(url, segmentCount: 1, httpHeaders: [:], startsLow: false) {
        continuation.resume(returning: $0)
      }
    }

    #expect(error == nil)
    #expect(
      SJMediaCacheServer.shared().isFullyStoredAsset(for: try #require(URL(string: url))))
    // The library lets go of a segment after it has reported the end of its preload.
    try await waitUntil { openCacheFiles().subtracting(openBefore).isEmpty }
  }

  /// The files of the cache server's segments that this process holds open.
  private func openCacheFiles() -> Set<String> {
    Set(
      (0..<getdtablesize()).compactMap { file in
        var path = [CChar](repeating: 0, count: Int(PATH_MAX))
        guard fcntl(file, F_GETPATH, &path) != -1 else { return nil }
        let name = String(cString: path)
        return name.hasSuffix(".ts") ? name : nil
      })
  }

  @Test func downloadsBegunAheadOfAVideoThatIsLeftEndAndStoreNothing() async throws {
    let cacheManager = try listeningCacheManager()
    let clip = "/clips/clip-f"
    // Without its master playlist the cache server never asks for the other files.
    let origin = try StubServer(answers: [
      "\(clip)/720p/clip-f_720_00001.ts": (0, String(repeating: "segment", count: 10_000))
    ])
    let url = "http://127.0.0.1:\(origin.port)\(clip)/clip-f.m3u8"
    let storedBytes = SJMediaCacheServer.shared().countOfBytesAllCaches

    let ended = try await downloadsEnded(of: clip) {
      cacheManager.preloadURL(url, segmentCount: 1, httpHeaders: [:], startsLow: false) { _ in }
      try await waitUntil { origin.requestedPaths.lines.count >= 5 }
      cacheManager.cancelPreload(forURL: url)
    }

    #expect(
      ended == [
        "\(clip)/720p/clip-f_720.m3u8", "\(clip)/720p/clip-f_720_00001.ts",
        "\(clip)/clip-f.m3u8", "\(clip)/clip-f_720.m3u8", "\(clip)/clip-f_720_00001.ts",
      ])
    #expect(SJMediaCacheServer.shared().countOfBytesAllCaches == storedBytes)
  }

  @Test(arguments: [7_000, 1_048_576, 2_450_000])
  func theSegmentOfATileIsLoadedInTheBlocksTheEdgeWasAskedFor(size: Int) async throws {
    let cacheManager = try listeningCacheManager()
    let name = "clip-\(size)"
    let clip = "/clips/\(name)"
    let segment = "\(clip)/720p/\(name)_720_00001.ts"
    let contents = String(String(repeating: "segment", count: size / 7 + 1).prefix(size))
    let origin = try StubServer(answers: [
      "\(clip)/\(name).m3u8": (
        0.1,
        "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000,AVERAGE-BANDWIDTH=900\nlow/low.m3u8\n"
          + "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=1800,BANDWIDTH=2000\n720p/\(name)_720.m3u8\n"
      ),
      "\(clip)/720p/\(name)_720.m3u8": (
        0,
        "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\n\(name)_720_00001.ts\n#EXT-X-ENDLIST\n"
      ),
      segment: (0.05, contents),
    ])
    let url = "http://127.0.0.1:\(origin.port)\(clip)/\(name).m3u8"
    let blocks = Array(stride(from: 0, to: size, by: 1_048_576))
    let storedBytes = SJMediaCacheServer.shared().countOfBytesAllCaches

    let asked = try await requests { _ in
      cacheManager.preloadURL(url, segmentCount: 0, httpHeaders: [:], startsLow: false) { #expect($0 == nil) }
      try await waitUntil {
        origin.requestedPaths.lines.filter { $0 == segment }.count >= max(blocks.count, 2)
      }
    }
    // The files in both places are asked for with the master playlist. How many blocks follow the
    // second is only known from an answer.
    let likelyFiles = ["\(clip)/720p/\(name)_720", "\(clip)/\(name)_720"].flatMap {
      ["\($0).m3u8", "\($0)_00001.ts bytes=0-0", "\($0)_00001.ts bytes=1048576-1048576"]
    }
    let otherBlocks = blocks.dropFirst(2).map { "\(segment) bytes=\($0)-\($0)" }
    #expect(asked == ["\(clip)/\(name).m3u8"] + likelyFiles + otherBlocks)
    #expect(SJMediaCacheServer.shared().countOfBytesAllCaches == storedBytes)

    let loaded = try await requests { _ in
      let error: Error? = await withCheckedContinuation { continuation in
        cacheManager.preloadURL(url, segmentCount: 1, httpHeaders: [:], startsLow: false) {
          continuation.resume(returning: $0)
        }
      }
      #expect(error == nil)
    }
    #expect(
      loaded.filter { $0.hasPrefix("\(segment) ") }
        == blocks.map { "\(segment) bytes=\($0)-\(min($0 + 1_048_576, size) - 1)" })
    // What is stored is the whole segment.
    var file = cacheManager.resolvedURL(for: try #require(URL(string: url)))
    for _ in 0..<2 {
      let playlist = String(decoding: try await URLSession.shared.data(from: file).0, as: UTF8.self)
      let next = try #require(playlist.split(separator: "\n").last { !$0.hasPrefix("#") })
      file = try #require(URL(string: String(next), relativeTo: file)).absoluteURL
    }
    #expect(try await URLSession.shared.data(from: file).0 == Data(contents.utf8))
    // One byte of each block for the tile, then each block. The playlists were kept.
    let segments = Array(repeating: segment, count: max(blocks.count, 2) + blocks.count)
    let otherSegment = "\(clip)/\(name)_720_00001.ts"
    #expect(
      origin.requestedPaths.lines.sorted()
        == ["\(clip)/720p/\(name)_720.m3u8"] + segments
        + ["\(clip)/\(name).m3u8", "\(clip)/\(name)_720.m3u8", otherSegment, otherSegment])
  }

  @Test func theFilesOfATileInNoKnownPlaceAreAskedForAsTheyAreNamed() async throws {
    let cacheManager = try listeningCacheManager()
    let clip = "/clips/clip-h"
    let origin = try StubServer(answers: [
      "\(clip)/clip-h.m3u8": (
        0.1, "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000\n540p/index.m3u8\n"
      ),
      "\(clip)/540p/index.m3u8": (
        0, "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nfirst.ts\n#EXT-X-ENDLIST\n"
      ),
      "\(clip)/540p/first.ts": (0, "segment"),
      // Refused: there are none.
      "\(clip)/720p/clip-h_720_00001.ts": (0, ""),
      "\(clip)/clip-h_720_00001.ts": (0, ""),
      "\(clip)/540p/00001.ts": (0, ""),
    ])
    let url = "http://127.0.0.1:\(origin.port)\(clip)/clip-h.m3u8"

    let asked = try await requests { _ in
      cacheManager.preloadURL(url, segmentCount: 0, httpHeaders: [:], startsLow: false) { _ in }
      try await waitUntil { origin.requestedPaths.lines.contains("\(clip)/540p/first.ts") }
    }
    #expect(
      asked.suffix(5) == [
        "\(clip)/540p/index.m3u8", "\(clip)/540p/00001.ts bytes=0-0",
        "\(clip)/540p/00001.ts bytes=1048576-1048576", "\(clip)/540p/first.ts bytes=0-0",
        "\(clip)/540p/first.ts bytes=1048576-1048576",
      ])

    let begun = try await requests { _ in
      // The files of a tile are asked for once.
      cacheManager.preloadURL(url, segmentCount: 0, httpHeaders: [:], startsLow: false) { _ in }
      _ = cacheManager.resolvedURL(for: try #require(URL(string: url)))
    }
    #expect(begun == ["\(clip)/540p/first.ts bytes=0-6"])
  }

  /// AVPlayer asks for the first segment after two answers. It is begun before AVPlayer asks at all.
  @Test func theFirstSegmentOfATileIsBegunAsItsPlayerIsMade() async throws {
    let cacheManager = try listeningCacheManager()
    let clip = "/clips/clip-g"
    let segment = "\(clip)/720p/clip-g_720_00001.ts"
    let origin = try StubServer(answers: [
      "\(clip)/clip-g.m3u8": (
        0, "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000\n720p/clip-g_720.m3u8\n"
      ),
      "\(clip)/720p/clip-g_720.m3u8": (
        0, "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nclip-g_720_00001.ts\n#EXT-X-ENDLIST\n"
      ),
      segment: (0, "segment"),
    ])
    let url = "http://127.0.0.1:\(origin.port)\(clip)/clip-g.m3u8"
    _ = try await requests { _ in
      cacheManager.preloadURL(url, segmentCount: 0, httpHeaders: [:], startsLow: false) { _ in }
      try await waitUntil { origin.requestedPaths.lines.contains(segment) }
    }

    let begun = try await requests { _ in
      _ = cacheManager.resolvedURL(for: try #require(URL(string: url)))
    }
    #expect(begun == ["\(segment) bytes=0-6"])
  }

  /// Videos had their playlists in two places, and a tile asks for both before it knows which quality
  /// is chosen.
  @Test func theFirstSegmentOfATileIsThatOfTheChosenQuality() async throws {
    let cacheManager = try listeningCacheManager()
    let clip = "/clips/clip-q"
    func playlist(_ name: String) -> String {
      "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\n\(name)\n#EXT-X-ENDLIST\n"
    }
    // The playlist of the other quality comes after the chosen one's, the master playlist last.
    let origin = try StubServer(answers: [
      "\(clip)/720p/clip-q_720.m3u8": (0, playlist("clip-q_720_00001.ts")),
      "\(clip)/clip-q_720.m3u8": (0.1, playlist("clip-q_720_00001.ts")),
      "\(clip)/clip-q.m3u8": (
        0.2,
        "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2000000\n720p/clip-q_720.m3u8\n"
          + "#EXT-X-STREAM-INF:BANDWIDTH=1000000\nclip-q_720.m3u8\n"
      ),
      "\(clip)/720p/clip-q_720_00001.ts": (0, "segment"),
      "\(clip)/clip-q_720_00001.ts": (0, "segment"),
    ])
    let url = "http://127.0.0.1:\(origin.port)\(clip)/clip-q.m3u8"
    _ = try await requests { _ in
      cacheManager.preloadURL(url, segmentCount: 0, httpHeaders: [:], startsLow: false) { _ in }
      try await Task.sleep(nanoseconds: 300_000_000)
    }

    let begun = try await requests { _ in
      _ = cacheManager.resolvedURL(for: try #require(URL(string: url)))
    }
    #expect(begun == ["\(clip)/720p/clip-q_720_00001.ts bytes=0-6"])
  }

  /// The CDN keeps a copy of a file for each kind of encoding asked for.
  @Test func aPreloadAsksForTheCopiesAVPlayerAsksFor() throws {
    let cacheManager = VideoPlayerCacheManager()
    VideoPlayerCacheManager.cacheServerStartQueue.sync {}
    for (file, encoding) in [("a.m3u8", "gzip"), ("a_00001.ts", "identity")] {
      let url = try #require(URL(string: "http://127.0.0.1:9/\(file)"))
      let request = NSMutableURLRequest(url: url)
      SJMediaCacheServer.shared().requestHandler?(request)
      #expect(request.value(forHTTPHeaderField: "Accept-Encoding") == encoding)
    }
    withExtendedLifetime(cacheManager) {}
  }

  // MARK: - Throughput Estimate Tests

  @Test func aVideoUsesUpToSixtyPercentOfTheEstimate() {
    #expect(
      VideoPlayerCacheManager.indexOfPreferredVariant(
        withBandwidths: [3_900_000, 2_100_000, 1_100_000],
        averageBandwidths: [2_600_000, 1_400_000, 800_000],
        estimatedBitsPerSecond: 3_500_000, networkKind: .unconstrained) == 1)
  }

  /// Two downloads of 0.5 MB side by side in 2 s: 4 Mbit/s, though each alone shows 2.
  private func measureTwoDownloadsSideBySide() async throws {
    VideoPlayerCacheManager.cacheServerStartQueue.sync {}
    // The estimate starts anew once the kind of network is known.
    try await Task.sleep(nanoseconds: 500_000_000)
    let server = SJMediaCacheServer.shared()
    let request = NSMutableURLRequest(url: try #require(URL(string: "https://example.com/1.ts")))
    server.requestHandler?(request)
    for _ in 0..<2 {
      _ = server.writeDataEncryptor?(request as URLRequest, 0, Data(count: 500_000))
    }
    server.metricsHandler?(
      URLSession.shared, StubDownload(request: request as URLRequest, byteCount: 500_000),
      StubDownloadMetrics(seconds: 2))
  }

  @Test func downloadsSideBySideAreMeasuredTogether() async throws {
    let cacheManager = VideoPlayerCacheManager()
    try await measureTwoDownloadsSideBySide()
    #expect(cacheManager.estimatedBitsPerSecond == 4_000_000)
  }

  #if os(iOS)
    @Test func theNextLaunchStartsWithTheEstimate() async throws {
      let key = "FVPVideoPlayerSavedThroughputEstimate"
      let cacheManager = VideoPlayerCacheManager()
      try await measureTwoDownloadsSideBySide()
      NotificationCenter.default.post(
        name: UIApplication.didEnterBackgroundNotification, object: nil)

      let saved = try #require(UserDefaults.standard.array(forKey: key))
      let rawKind = try #require(saved[1] as? Int)
      let kind = try #require(FVPNetworkKind(rawValue: rawKind))
      #expect(VideoPlayerCacheManager.savedEstimate(for: kind) == 4_000_000)
      let other: FVPNetworkKind = kind == .expensive ? .unconstrained : .expensive
      #expect(VideoPlayerCacheManager.savedEstimate(for: other) == 0)
      #expect(cacheManager.estimatedBitsPerSecond == 4_000_000)

      UserDefaults.standard.set(
        [4_000_000, kind.rawValue, Date(timeIntervalSinceNow: -31 * 60)], forKey: key)
      #expect(VideoPlayerCacheManager.savedEstimate(for: kind) == 0)
      UserDefaults.standard.removeObject(forKey: key)
    }
  #endif

  // MARK: - Low Start Tests

  /// A media playlist of segments of 4 s, but for the ones given.
  private func playlist(
    _ quality: Int, count: Int = 3, first: String = "4.000000", last: String = "2.000000"
  ) -> String {
    let segments = (1...count).map {
      "#EXTINF:\($0 == 1 ? first : $0 == count ? last : "4.000000"),\na_\(quality)_\($0).ts\n"
    }
    return "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:0\n"
      + "#EXT-X-PLAYLIST-TYPE:VOD\n" + segments.joined() + "#EXT-X-ENDLIST\n"
  }

  private func lowStartPlaylist(low: String, own: String) throws -> String? {
    FVPLowStart.playlist(
      withLowPlaylist: low, at: try #require(URL(string: "http://127.0.0.1:9/low/a.m3u8")),
      playlist: own, at: try #require(URL(string: "http://127.0.0.1:9/own/a.m3u8")))
  }

  @Test func aLowStartHoldsTheVideoTwiceAndOnlyItsFirstSegmentLow() throws {
    let own = "http://127.0.0.1:9/own/a_720"
    #expect(
      try lowStartPlaylist(low: playlist(360), own: playlist(720)) == """
        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-TARGETDURATION:4
        #EXT-X-MEDIA-SEQUENCE:0
        #EXT-X-PLAYLIST-TYPE:VOD
        #EXT-X-PROGRAM-DATE-TIME:2001-01-01T01:00:00.000Z
        #EXTINF:4.000000,
        http://127.0.0.1:9/low/a_360_1.ts
        #EXT-X-DISCONTINUITY
        #EXTINF:4.000000,
        \(own)_2.ts
        #EXTINF:2.000000,
        \(own)_3.ts
        #EXT-X-DISCONTINUITY
        #EXT-X-PROGRAM-DATE-TIME:2001-01-02T00:00:00.000Z
        #EXTINF:4.000000,
        \(own)_1.ts
        #EXTINF:4.000000,
        \(own)_2.ts
        #EXTINF:2.000000,
        \(own)_3.ts
        #EXT-X-ENDLIST

        """)
  }

  @Test func aVideoThatIsNotPlainThroughoutHasNoLowStart() throws {
    let own = playlist(720)
    let first = "#EXTINF:4.000000,\na_720_1.ts"
    // One segment, another number of them, or a first one of another length.
    #expect(try lowStartPlaylist(low: playlist(360, count: 1), own: playlist(720, count: 1)) == nil)
    #expect(try lowStartPlaylist(low: playlist(360, count: 2), own: own) == nil)
    #expect(try lowStartPlaylist(low: playlist(360, first: "3.9"), own: own) == nil)
    // Live, or not a playlist at all.
    let live = own.replacingOccurrences(of: "#EXT-X-ENDLIST\n", with: "")
    #expect(try lowStartPlaylist(low: playlist(360), own: live) == nil)
    #expect(try lowStartPlaylist(low: playlist(360), own: "") == nil)
    #expect(try lowStartPlaylist(low: "<html>\n</html>\n", own: own) == nil)
    // A length or an address that cannot be read.
    #expect(try lowStartPlaylist(low: playlist(360), own: playlist(720, last: "x")) == nil)
    let unreadable = own.replacingOccurrences(of: "a_720_2.ts", with: "http://[a_720_2.ts")
    #expect(try lowStartPlaylist(low: playlist(360), own: unreadable) == nil)
    // Tags of which it is not known what they mean for the video a second time.
    for tag in [
      "#EXT-X-KEY:METHOD=AES-128,URI=\"a.key\"", "#EXT-X-MAP:URI=\"a.mp4\"", "#EXT-X-DISCONTINUITY",
      "#EXT-X-BYTERANGE:1000@0", "#EXT-X-PLAYLIST-TYPE:EVENT", "#EXT-X-SOMETHING-NEW",
    ] {
      for place in [first, "#EXTINF:2.000000"] {
        let other = own.replacingOccurrences(of: place, with: "\(tag)\n\(place)")
        #expect(other != own)
        #expect(try lowStartPlaylist(low: playlist(360), own: other) == nil, "\(tag)")
      }
    }
  }

  @Test func theQualityOfAVideoIsKnownFromAPlaylistWithOne() throws {
    let url = try #require(URL(string: "http://127.0.0.1:9/a.m3u8?url=1"))
    let stream = "#EXT-X-STREAM-INF:BANDWIDTH=1000000\n"
    let quality = { FVPLowStart.qualityPlaylistURL(inMasterPlaylist: $0, at: url)?.absoluteString }
    #expect(quality("#EXTM3U\n\(stream)/b/c.m3u8?url=2\n") == "http://127.0.0.1:9/b/c.m3u8?url=2")
    #expect(quality("#EXTM3U\n\(stream)b.m3u8\n\(stream)c.m3u8\n") == nil)
    #expect(quality("#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,URI=\"d.m3u8\"\n\(stream)b.m3u8\n") == nil)
    #expect(quality(playlist(720)) == nil)
  }

  /// A cache manager on a connection measured with `samples`, in bits per second.
  private func cacheManager(measuring samples: [Double]) async throws -> VideoPlayerCacheManager {
    let cacheManager = try listeningCacheManager()
    // The estimate starts anew once the kind of network is known.
    try await Task.sleep(nanoseconds: 500_000_000)
    samples.forEach { cacheManager.addThroughputSample($0) }
    return cacheManager
  }

  @Test(arguments: [
    ([], false), ([5_000_000], false), ([5_000_000, 5_000_000], true),
    ([8_000_000, 8_000_000], false), ([2_000_000, 40_000_000], false),
    ([40_000_000, 2_000_000, 2_000_000, 2_000_000], false),
  ] as [([Double], Bool)])
  func onlyAConnectionMeasuredAsSlowGivesALowStart(samples: [Double], isLow: Bool) async throws {
    let cacheManager = try await cacheManager(measuring: samples)
    let url = try #require(URL(string: "http://127.0.0.1:9/clips/a/a.m3u8"))
    let resolved = cacheManager.resolvedURL(for: url)
    #expect(resolved.host == "127.0.0.1")
    #expect((cacheManager.lowStart(for: url, resolvedURL: resolved) != nil) == isLow)
    // Not cached, or not an HLS video.
    #expect(cacheManager.lowStart(for: url, resolvedURL: url) == nil)
    let file = try #require(URL(string: "http://127.0.0.1:9/clips/a/a.mp4"))
    #expect(
      cacheManager.lowStart(for: file, resolvedURL: cacheManager.resolvedURL(for: file)) == nil)
  }

  /// An origin with a video of two qualities.
  private func origin(of name: String) throws -> StubServer {
    let clip = "/clips/\(name)"
    func playlist(_ quality: Int) -> String {
      self.playlist(quality).replacingOccurrences(of: "a_\(quality)_", with: "\(name)_\(quality)_0000")
    }
    return try StubServer(answers: [
      "\(clip)/\(name).m3u8": (
        0.1,
        "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=360x640\n360p/\(name)_360.m3u8\n"
          + "#EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=720x1280\n720p/\(name)_720.m3u8\n"
      ),
      "\(clip)/360p/\(name)_360.m3u8": (0, playlist(360)),
      "\(clip)/720p/\(name)_720.m3u8": (0, playlist(720)),
      "\(clip)/360p/\(name)_360_00001.ts": (0, "low segment"),
      "\(clip)/720p/\(name)_720_00001.ts": (0, "own segment"),
    ])
  }

  private func preload(
    _ url: String, with cacheManager: VideoPlayerCacheManager, startsLow: Bool
  ) async -> Error? {
    await withCheckedContinuation { continuation in
      cacheManager.preloadURL(url, segmentCount: 1, httpHeaders: [:], startsLow: startsLow) {
        continuation.resume(returning: $0)
      }
    }
  }

  // The app's own requests. The cache server's follow from them.
  @Test(arguments: [
    ("clip-fast", 40_000_000, true), ("clip-story", 5_000_000, false), ("clip-new", 0, true),
  ] as [(String, Double, Bool)])
  func aVideoWithoutALowStartIsLoadedAsEver(
    name: String, speed: Double, startsLow: Bool
  ) async throws {
    let cacheManager = try await cacheManager(measuring: speed > 0 ? [speed, speed] : [])
    let origin = try origin(of: name)
    let clip = "/clips/\(name)"
    #expect(
      await preload(
        "http://127.0.0.1:\(origin.port)\(clip)/\(name).m3u8", with: cacheManager,
        startsLow: startsLow) == nil)
    try await Task.sleep(nanoseconds: 200_000_000)
    #expect(
      origin.requestedPaths.lines.sorted() == [
        "\(clip)/720p/\(name)_720.m3u8", "\(clip)/720p/\(name)_720_00001.ts",
        "\(clip)/\(name).m3u8", "\(clip)/\(name)_720.m3u8", "\(clip)/\(name)_720_00001.ts",
      ])
  }

  @Test func onASlowConnectionAPreloadFetchesTheLowSegmentAndThePlayerNothingElse() async throws {
    let cacheManager = try await cacheManager(measuring: [5_000_000, 5_000_000])
    for name in ["clip-slow-1", "clip-slow-2"] {
      let origin = try origin(of: name)
      let clip = "/clips/\(name)"
      let address = "http://127.0.0.1:\(origin.port)\(clip)/\(name).m3u8"
      #expect(await preload(address, with: cacheManager, startsLow: true) == nil)
      try await Task.sleep(nanoseconds: 200_000_000)
      let files = [
        "\(clip)/360p/\(name)_360.m3u8", "\(clip)/360p/\(name)_360_00001.ts",
        "\(clip)/720p/\(name)_720.m3u8", "\(clip)/\(name).m3u8", "\(clip)/\(name)_720.m3u8",
      ]
      #expect(origin.requestedPaths.lines.sorted() == files)

      let url = try #require(URL(string: address))
      let lowStart = try #require(
        cacheManager.lowStart(for: url, resolvedURL: cacheManager.resolvedURL(for: url)))
      try await waitUntil { lowStart.lowDuration == 4 }
      #expect(origin.requestedPaths.lines.sorted() == files)
    }
  }

  @Test func lowStartsArePreloadedTwoAtATimeAndNotOnceCanceled() async throws {
    let cacheManager = try await cacheManager(measuring: [5_000_000, 5_000_000])
    let origins = try (1...4).map { try origin(of: "clip-row-\($0)") }
    let addresses = origins.enumerated().map {
      "http://127.0.0.1:\($1.port)/clips/clip-row-\($0 + 1)/clip-row-\($0 + 1).m3u8"
    }
    async let first = preload(addresses[0], with: cacheManager, startsLow: true)
    async let second = preload(addresses[1], with: cacheManager, startsLow: true)
    async let third = preload(addresses[2], with: cacheManager, startsLow: true)
    async let fourth = preload(addresses[3], with: cacheManager, startsLow: true)
    // The master playlists take 100 ms.
    try await waitUntil { origins.filter { !$0.requestedPaths.lines.isEmpty }.count == 2 }
    try await Task.sleep(nanoseconds: 50_000_000)
    let begun = origins.map { !$0.requestedPaths.lines.isEmpty }
    #expect(begun.filter { $0 }.count == 2)
    let waiting = try #require(begun.lastIndex(of: false))
    cacheManager.cancelPreload(forURL: addresses[waiting])

    let errors = await [first, second, third, fourth]
    #expect(errors.map { $0 != nil } == (0..<4).map { $0 == waiting })
    #expect(origins.map { $0.requestedPaths.lines.isEmpty } == (0..<4).map { $0 == waiting })
  }

  // The cache server ends a prefetch that is canceled before its turn without an answer.
  @Test func lowStartsCanceledInTheCacheServersQueueGiveTheirPlacesBack() async throws {
    let cacheManager = try await cacheManager(measuring: [5_000_000, 5_000_000])
    // They take both turns of the cache server for a second.
    let slow = try (1...2).map {
      try StubServer(answers: [
        "/slow-\($0).m3u8": (
          1, "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nslow.ts\n#EXT-X-ENDLIST\n"
        ),
        "/slow.ts": (0, "segment"),
      ])
    }
    var slowPreloadsDone = 0
    for (index, server) in slow.enumerated() {
      cacheManager.preloadURL(
        "http://127.0.0.1:\(server.port)/slow-\(index + 1).m3u8", segmentCount: 1,
        httpHeaders: [:], startsLow: false) { _ in slowPreloadsDone += 1 }
    }
    let origins = try (1...3).map { try origin(of: "clip-turn-\($0)") }
    let addresses = origins.enumerated().map {
      "http://127.0.0.1:\($1.port)/clips/clip-turn-\($0 + 1)/clip-turn-\($0 + 1).m3u8"
    }
    for address in addresses {
      cacheManager.preloadURL(address, segmentCount: 1, httpHeaders: [:], startsLow: true) { _ in }
    }
    // The first two know what to fetch after 100 ms and wait for the cache server.
    try await Task.sleep(nanoseconds: 500_000_000)
    #expect(origins.map { $0.requestedPaths.lines.isEmpty } == [false, false, true])
    #expect(slowPreloadsDone == 0)
    addresses.prefix(2).forEach { cacheManager.cancelPreload(forURL: $0) }

    try await waitUntil { slowPreloadsDone == 2 }
    try await waitUntil {
      origins[2].requestedPaths.lines.contains { $0.hasSuffix("clip-turn-3_360_00001.ts") }
    }
  }

  @Test func aPreloadCanceledBeforeItKnowsItsSegmentFetchesNone() async throws {
    let cacheManager = try await cacheManager(measuring: [5_000_000, 5_000_000])
    let name = "clip-left"
    let origin = try origin(of: name)
    let address = "http://127.0.0.1:\(origin.port)/clips/\(name)/\(name).m3u8"
    async let error = preload(address, with: cacheManager, startsLow: true)
    try await waitUntil { !origin.requestedPaths.lines.isEmpty }
    cacheManager.cancelPreload(forURL: address)
    #expect(await error != nil)
    #expect(!origin.requestedPaths.lines.contains { $0.hasSuffix("720_00001.ts") })
  }

  /// A video of 20 s, its first 4 s low, at `seconds` of its item.
  private func lowStartPlayer(
    at seconds: Double, item: AVPlayerItem? = nil
  ) throws -> (FVPVideoPlayer, SetTimePlayer, StubEventListener) {
    let item = try item ?? TwoRoundItem.make()
    let avPlayer = SetTimePlayer(playerItem: item)
    avPlayer.seconds = seconds
    (item as? TwoRoundItem)?.player = avPlayer
    let player = FVPVideoPlayer(
      playerItem: StubPlayerItem(), avFactory: StubFVPAVFactory(player: avPlayer),
      viewProvider: StubViewProvider())
    let url = try #require(URL(string: "https://example.com/a.m3u8"))
    let resolvedURL = try #require(URL(string: "http://127.0.0.1:9/a.m3u8"))
    let playlist = try lowStartPlaylist(
      low: playlist(360, count: 5, last: "4.000000"),
      own: playlist(720, count: 5, last: "4.000000"))
    player.lowStart = FVPLowStart(videoURL: url, resolvedURL: resolvedURL) { $0(playlist) }
    let listener = StubEventListener()
    player.eventListener = listener
    return (player, avPlayer, listener)
  }

  @Test func aLowStartReportsTheLengthAndThePositionOfTheVideo() throws {
    let (player, avPlayer, listener) = try lowStartPlayer(at: 0)
    #expect(listener.initializationDuration == 20_000)
    for (time, position) in [
      (0, 0), (3.5, 3_500), (19.9, 19_900), (20.3, 20_000), (20.5, 0), (23.5, 3_000),
    ] {
      avPlayer.seconds = time
      var error: FlutterError?
      #expect(player.position(&error)?.intValue == position)
    }
  }

  @Test func aLowStartReportsWhatIsLoadedOfTheVideo() throws {
    let item = try TwoRoundItem.make()
    let (player, avPlayer, listener) = try lowStartPlayer(at: 1, item: item)
    item.load(0...8)
    #expect(listener.bufferRegions == [[0, 8_000]])
    // The second round is not more of the video.
    avPlayer.seconds = 15
    item.load(12...26)
    #expect(listener.bufferRegions == [[12_000, 8_000]])
    avPlayer.seconds = 21
    item.load(16...30)
    #expect(listener.bufferRegions == [[0, 9_500]])
    withExtendedLifetime(player) {}
  }

  @Test func aLowStartRepeatsInItsOwnQuality() throws {
    let item = try TwoRoundItem.make()
    let (player, _, listener) = try lowStartPlayer(at: 40.5, item: item)
    var error: FlutterError?
    player.setLooping(true, error: &error)
    NotificationCenter.default.post(name: .AVPlayerItemDidPlayToEndTime, object: item)
    #expect(item.secondRoundPosition == 0)
    #expect(!listener.isCompleted)
    #expect(!item.forwardPlaybackEndTime.isValid)
  }

  // The second round's start in the item, whether the video repeats, how far it is loaded -> repeats
  @Test(arguments: [
    // The sound is longer than the picture: the item would go on with it.
    (20.5, true, 26.0, true),
    // The media is shorter than the playlist says: the second round plays already.
    (19.5, true, 26.0, false),
    (20.5, true, 20.5, false), (20.5, false, 26.0, false),
  ])
  func aLowStartRepeatsWhereTheVideoEnds(
    secondRoundStart: Double, isLooping: Bool, loaded: Double, repeats: Bool
  ) throws {
    let item = try TwoRoundItem.make()
    item.secondRoundStart = secondRoundStart
    let (player, avPlayer, _) = try lowStartPlayer(at: 0, item: item)
    var error: FlutterError?
    player.setLooping(isLooping, error: &error)
    avPlayer.seconds = 20
    item.load(12...loaded)
    let boundary = try #require(avPlayer.boundary)
    #expect(boundary.seconds == 20)
    boundary.block()
    #expect(item.secondRoundPosition == (repeats ? 0 : nil))
    player.disposeWithError(&error)
    #expect(avPlayer.boundary == nil)
  }

  // No such video is asked to start low. One that is ends where it should.
  @Test(arguments: [(5.0, 20.0), (25.0, 40.5)])
  func aLowStartThatDoesNotRepeatEndsWithTheVideo(seconds: Double, end: Double) throws {
    let item = try TwoRoundItem.make()
    let (player, _, listener) = try lowStartPlayer(at: seconds, item: item)
    var error: FlutterError?
    player.setLooping(false, error: &error)
    #expect(item.forwardPlaybackEndTime.seconds == end)
    NotificationCenter.default.post(name: .AVPlayerItemDidPlayToEndTime, object: item)
    #expect(listener.isCompleted)
  }

  // position asked for, where the item is, whether it plays -> where in the item it goes, or in the
  // second round
  @Test(arguments: [
    // Forward, and back to what was sharp, in the round that plays.
    (10_000, 2.0, true, 10.0, nil), (6_000, 12.0, true, 6.0, nil), (6_000, 32.0, true, 26.5, nil),
    // Back to the first 4 s: low only for one that has not been past them, or that is put back.
    (1_000, 2.0, true, 1.0, nil), (1_000, 12.0, true, nil, 1.0), (0, 12.0, true, nil, 0.0),
    (1_000, 12.0, false, nil, 1.0), (0, 12.0, false, 0.0, nil), (0, 32.0, false, 20.5, nil),
    // To its end.
    (20_000, 12.0, true, 20.0, nil), (20_000, 32.0, true, 40.5, nil),
  ] as [(Int, Double, Bool, Double?, Double?)])
  func aLowStartIsSoughtInTheVideo(
    position: Int, seconds: Double, isPlaying: Bool, itemSeconds: Double?,
    secondRoundPosition: Double?
  ) async throws {
    let item = try TwoRoundItem.make()
    let (player, avPlayer, _) = try lowStartPlayer(at: seconds, item: item)
    var error: FlutterError?
    if isPlaying { player.playWithError(&error) }
    await asyncSeekTo(player: player, time: position)
    #expect(avPlayer.seekTime?.seconds == itemSeconds)
    #expect(item.secondRoundPosition == secondRoundPosition)
  }

  @Test func aPausedLowStartAlreadyAtThePositionIsNotSought() async throws {
    let (player, avPlayer, _) = try lowStartPlayer(at: 23.5)
    await asyncSeekTo(player: player, time: 3_000)
    #expect(avPlayer.seekTime == nil)
  }

  /// A low start as Dart leaves it once it is ready, that loads 3 s ahead while it is paused.
  private func pausedLowStart(
    at seconds: Double, item: TwoRoundItem, cacheManager: VideoPlayerCacheManager
  ) throws -> (FVPVideoPlayer, SetTimePlayer) {
    let (player, avPlayer, _) = try lowStartPlayer(at: seconds, item: item)
    player.cacheManager = cacheManager
    var error: FlutterError?
    player.configureBuffering(
      preloadForwardBufferDuration: 3, automaticallyWaitsToMinimizeStalling: true)
    player.setLooping(true, error: &error)
    player.pauseWithError(&error)
    return (player, avPlayer)
  }

  // It has an end time in the round that plays, except near the end of the item.
  @Test(arguments: [(0.0, 3.0), (12.0, 15.0), (19.0, 22.0), (30.0, 33.0), (38.0, nil)])
  func aPausedLowStartEndsWhereItsPreloadDoes(seconds: Double, end: Double?) async throws {
    let cacheManager = try await cacheManager(measuring: [5_000_000, 5_000_000])
    let url = try #require(URL(string: "lowstart://127.0.0.1:9/a.m3u8"))
    let item = TwoRoundItem(asset: AVURLAsset(url: url), automaticallyLoadedAssetKeys: nil)
    let (player, _) = try pausedLowStart(at: seconds, item: item, cacheManager: cacheManager)
    #expect(item.forwardPlaybackEndTime.isValid == (end != nil))
    if let end { #expect(item.forwardPlaybackEndTime.seconds == end) }

    var error: FlutterError?
    player.playWithError(&error)
    #expect(!item.forwardPlaybackEndTime.isValid)

    // One that does not repeat after all keeps the end it then gets.
    player.setLooping(false, error: &error)
    let itsEnd = item.forwardPlaybackEndTime
    player.pauseWithError(&error)
    player.playWithError(&error)
    #expect(itsEnd.isValid && item.forwardPlaybackEndTime == itsEnd)
  }

  @Test func aLowStartGoesOnAsTheWholeVideoOnAnAirPlayReceiver() async throws {
    let url = try #require(URL(string: "lowstart://127.0.0.1:9/a.m3u8"))
    let cachedItem = TwoRoundItem(asset: AVURLAsset(url: url), automaticallyLoadedAssetKeys: nil)
    let (player, avPlayer, _) = try lowStartPlayer(at: 26.5, item: cachedItem)
    avPlayer.startExternalPlayback()
    await withCheckedContinuation { continuation in
      DispatchQueue.main.async { continuation.resume() }
    }
    let item = try #require(avPlayer.currentItem)
    #expect((item.asset as? AVURLAsset)?.url.absoluteString == "https://example.com/a.m3u8")
    #expect(item.currentTime().seconds == 6)
    #expect(player.lowStart == nil)
  }

  // MARK: - Audio Track Tests

  // Tests getAudioTracks with a regular MP4 video file using real AVFoundation.
  // Regular MP4 files do not have media selection groups, so getAudioTracks returns an empty array.
  @Test func getAudioTracksWithRealMP4Video() async throws {
    let realObjectFactory = FVPDefaultAVFactory()
    let testURL = try #require(URL(string: mp4TestURI))
    let player = FVPVideoPlayer(
      playerItem: playerItem(with: testURL, factory: realObjectFactory),
      avFactory: realObjectFactory,
      viewProvider: StubViewProvider())

    await withCheckedContinuation { continuation in
      let listener = StubEventListener(onInitialized: { continuation.resume() })
      player.eventListener = listener
    }

    // Now test getAudioTracks
    var error: FlutterError?
    let result = try #require(player.getAudioTracks(&error))
    #expect(error == nil)

    // Regular MP4 files do not have media selection groups for audio.
    // getAudioTracks only returns selectable audio tracks from HLS streams.
    #expect(result.count == 0)

    player.disposeWithError(&error)
  }

  // Tests getAudioTracks with an HLS stream using real AVFoundation.
  // HLS streams use media selection groups for audio track selection.
  @Test func getAudioTracksWithRealHLSStream() async throws {
    let realObjectFactory = FVPDefaultAVFactory()
    let hlsURL = try #require(URL(string: hlsTestURI))

    let player = FVPVideoPlayer(
      playerItem: playerItem(with: hlsURL, factory: realObjectFactory),
      avFactory: realObjectFactory,
      viewProvider: StubViewProvider())

    await withCheckedContinuation { continuation in
      let listener = StubEventListener(onInitialized: { continuation.resume() })
      player.eventListener = listener
    }

    // Now test getAudioTracks
    var error: FlutterError?
    let result = try #require(player.getAudioTracks(&error))
    #expect(error == nil)

    // For HLS streams with multiple audio options, we get media selection tracks.
    // The bee.m3u8 stream may or may not have multiple audio tracks.
    // We verify the method returns valid data without crashing.
    for track in result {
      #expect(track.displayName != nil)
      #expect(track.index >= 0)
    }

    player.disposeWithError(&error)
  }

  // Tests that getAudioTracks returns valid data for audio-only files.
  // Regular audio files do not have media selection groups, so getAudioTracks returns an empty array.
  @Test func getAudioTracksWithRealAudioFile() async throws {
    // TODO(stuartmorgan): Add more use of protocols in FVPVideoPlayer so that this test
    // can use a fake item/asset instead of loading an actual remote asset.
    let realObjectFactory = FVPDefaultAVFactory()
    let audioURL = try #require(URL(string: mp3AudioTestURI))

    let player = FVPVideoPlayer(
      playerItem: playerItem(with: audioURL, factory: realObjectFactory),
      avFactory: realObjectFactory,
      viewProvider: StubViewProvider())

    await withCheckedContinuation { continuation in
      let listener = StubEventListener(onInitialized: { continuation.resume() })
      player.eventListener = listener
    }

    // Now test getAudioTracks
    var error: FlutterError?
    let result = try #require(player.getAudioTracks(&error))
    #expect(error == nil)

    // Regular audio files do not have media selection groups.
    // getAudioTracks only returns selectable audio tracks from HLS streams.
    #expect(result.count == 0)

    player.disposeWithError(&error)
  }

  // Tests that getAudioTracks works correctly through the plugin API with a real video.
  // Regular MP4 files do not have media selection groups, so getAudioTracks returns an empty array.
  @Test func getAudioTracksViaPluginWithRealVideo() async throws {
    // TODO(stuartmorgan): Add more use of protocols in FVPVideoPlayer so that this test
    // can use a fake item/asset instead of loading an actual remote asset.
    let realObjectFactory = FVPDefaultAVFactory()
    let testURL = try #require(URL(string: mp4TestURI))
    let player = FVPVideoPlayer(
      playerItem: playerItem(with: testURL, factory: realObjectFactory),
      avFactory: realObjectFactory,
      viewProvider: StubViewProvider())

    // Wait for player to become ready
    let listener = StubEventListener()
    await withCheckedContinuation { continuation in
      listener.onInitialized = { continuation.resume() }
      player.eventListener = listener
    }

    // Now test getAudioTracks
    var error: FlutterError?
    let result = try #require(player.getAudioTracks(&error))
    #expect(error == nil)

    // Regular MP4 files do not have media selection groups.
    // getAudioTracks only returns selectable audio tracks from HLS streams.
    #expect(result.count == 0)

    player.disposeWithError(&error)
  }

  @Test func loadTracksWithMediaTypeIsCalledOnNewerOS() {
    if #available(iOS 15.0, macOS 12.0, *) {
      let mockAsset = TestAsset(duration: CMTimeMake(value: 1, timescale: 1), tracks: [])
      let item = StubPlayerItem(asset: mockAsset)

      let stubAVFactory = StubFVPAVFactory(player: nil, playerItem: item, pixelBufferSource: nil)
      let stubViewProvider = StubViewProvider()
      let _ = FVPVideoPlayer(
        playerItem: item, avFactory: stubAVFactory, viewProvider: stubViewProvider)
      #expect(mockAsset.loadedTracksAsynchronously)
    }
  }

  @Test func videoOutputIsConfiguredWithBT709ColorProperties() throws {
    let item = StubPlayerItem()
    let stubAVFactory = StubFVPAVFactory(player: nil, playerItem: item, pixelBufferSource: nil)
    let stubViewProvider = StubViewProvider()
    let _ = FVPVideoPlayer(
      playerItem: item, avFactory: stubAVFactory, viewProvider: stubViewProvider)

    // BT.709 color properties are required so AVFoundation tone-maps HDR sources
    // into the Flutter texture. Without them HDR samples arrive unconverted and
    // render washed out. See flutter/flutter#91241.
    let settings = try #require(stubAVFactory.lastOutputSettings)
    let colorProperties = try #require(
      settings[AVVideoColorPropertiesKey] as? [String: Any])
    #expect(
      colorProperties[AVVideoColorPrimariesKey] as? String == AVVideoColorPrimaries_ITU_R_709_2)
    #expect(
      colorProperties[AVVideoTransferFunctionKey] as? String
        == AVVideoTransferFunction_ITU_R_709_2)
    #expect(
      colorProperties[AVVideoYCbCrMatrixKey] as? String == AVVideoYCbCrMatrix_ITU_R_709_2)
  }

  // MARK: - Video Track Tests

  // Integration test for getVideoTracks with a non-HLS MP4 video over a live network request.
  // Non-HLS MP4 files don't have adaptive bitrate variants, so we expect empty media selection
  // tracks.
  @Test func getVideoTracksWithRealMP4Video() async throws {
    // TODO(stuartmorgan): Add more use of protocols in FVPVideoPlayer so that this test
    // can use a fake item/asset instead of loading an actual remote asset.
    let realObjectFactory = FVPDefaultAVFactory()
    let testURL = try #require(URL(string: mp4TestURI))

    let player = FVPVideoPlayer(
      playerItem: playerItem(with: testURL, factory: realObjectFactory),
      avFactory: realObjectFactory,
      viewProvider: StubViewProvider())

    await withCheckedContinuation { continuation in
      let listener = StubEventListener(onInitialized: { continuation.resume() })
      player.eventListener = listener
    }

    // Now test getVideoTracks
    await withCheckedContinuation { continuation in
      player.getVideoTracks { result, error in
        #expect(error == nil)
        #expect(result != nil)
        // For regular MP4 files, media selection tracks should be nil (no HLS variants)
        // The method returns empty data for non-HLS content
        continuation.resume()
      }
    }

    var disposeError: FlutterError?
    player.disposeWithError(&disposeError)
  }

  // Integration test for getVideoTracks with an HLS stream over a live network request.
  // HLS streams use AVAssetVariant API (iOS 15+) to enumerate available quality variants.
  @Test func getVideoTracksWithRealHLSStream() async throws {
    // TODO(stuartmorgan): Add more use of protocols in FVPVideoPlayer so that this test
    // can use a fake item/asset instead of loading an actual remote asset.
    let realObjectFactory = FVPDefaultAVFactory()
    let hlsURL = try #require(URL(string: hlsTestURI))

    let player = FVPVideoPlayer(
      playerItem: playerItem(with: hlsURL, factory: realObjectFactory),
      avFactory: realObjectFactory,
      viewProvider: StubViewProvider())

    await withCheckedContinuation { continuation in
      let listener = StubEventListener(onInitialized: { continuation.resume() })
      player.eventListener = listener
    }

    // Now test getVideoTracks
    await withCheckedContinuation { continuation in
      player.getVideoTracks { result, error in
        #expect(error == nil)
        #expect(result != nil)

        // For HLS streams on iOS 15+, we may have media selection tracks (variants)
        if #available(iOS 15.0, macOS 12.0, *) {
          // The bee.m3u8 stream may or may not have multiple video variants.
          // We verify the method returns valid data without crashing.
          if let mediaSelectionTracks = result?.mediaSelectionTracks {
            // If media selection tracks exist, they should have valid structure
            for track in mediaSelectionTracks {
              #expect(track.variantIndex >= 0)
              // Bitrate should be positive if present
              if let bitrate = track.bitrate {
                #expect(bitrate.intValue > 0)
              }
            }
          }
        }
        continuation.resume()
      }
    }

    var disposeError: FlutterError?
    player.disposeWithError(&disposeError)
  }

  // Tests selectVideoTrack sets preferredPeakBitRate correctly.
  @Test func selectVideoTrackSetsBitrate() async throws {
    // TODO(stuartmorgan): Add more use of protocols in FVPVideoPlayer so that this test
    // can use a fake item/asset instead of loading an actual remote asset.
    let realObjectFactory = FVPDefaultAVFactory()
    let testURL = try #require(URL(string: mp4TestURI))

    let player = FVPVideoPlayer(
      playerItem: playerItem(with: testURL, factory: realObjectFactory),
      avFactory: realObjectFactory,
      viewProvider: StubViewProvider())

    await withCheckedContinuation { continuation in
      let listener = StubEventListener(onInitialized: { continuation.resume() })
      player.eventListener = listener
    }

    var error: FlutterError?
    // Set a specific bitrate
    player.selectVideoTrack(withBitrate: 5_000_000, error: &error)
    #expect(error == nil)
    #expect(player.player.currentItem?.preferredPeakBitRate == 5_000_000)

    player.disposeWithError(&error)
  }

  // Tests selectVideoTrack with 0 bitrate enables auto quality selection.
  @Test func selectVideoTrackAutoQuality() async throws {
    // TODO(stuartmorgan): Add more use of protocols in FVPVideoPlayer so that this test
    // can use a fake item/asset instead of loading an actual remote asset.
    let realObjectFactory = FVPDefaultAVFactory()
    let testURL = try #require(URL(string: mp4TestURI))

    let player = FVPVideoPlayer(
      playerItem: playerItem(with: testURL, factory: realObjectFactory),
      avFactory: realObjectFactory,
      viewProvider: StubViewProvider())

    await withCheckedContinuation { continuation in
      let listener = StubEventListener(onInitialized: { continuation.resume() })
      player.eventListener = listener
    }

    var error: FlutterError?
    // First set a specific bitrate
    player.selectVideoTrack(withBitrate: 5_000_000, error: &error)
    #expect(error == nil)
    #expect(player.player.currentItem?.preferredPeakBitRate == 5_000_000)

    // Then set to auto quality (0)
    player.selectVideoTrack(withBitrate: 0, error: &error)
    #expect(error == nil)
    #expect(player.player.currentItem?.preferredPeakBitRate == 0)

    player.disposeWithError(&error)
  }

  // Tests that getVideoTracks works correctly through the plugin API with a real video.
  @Test func getVideoTracksViaPluginWithRealVideo() async throws {
    // TODO(stuartmorgan): Add more use of protocols in FVPVideoPlayer so that this test
    // can use a fake item/asset instead of loading an actual remote asset.
    let realObjectFactory = FVPDefaultAVFactory()
    let videoPlayerPlugin = try createInitializedPlugin(avFactory: realObjectFactory)

    var error: FlutterError?
    let identifiers = try videoPlayerPlugin.createTexturePlayer(
      options: CreationOptions(uri: mp4TestURI, httpHeaders: [:]))

    let player = videoPlayerPlugin.playersByIdentifier[identifiers.playerId] as! FVPVideoPlayer
    #expect(player != nil)

    // Wait for player item to become ready
    let item = try #require(player.player.currentItem)
    try await waitForPlayerItemStatus(item, state: .readyToPlay)

    // Now test getVideoTracks
    await withCheckedContinuation { continuation in
      player.getVideoTracks { result, error in
        #expect(error == nil)
        #expect(result != nil)
        continuation.resume()
      }
    }

    player.disposeWithError(&error)
  }

  // Tests selectVideoTrack via plugin API with HLS stream.
  @Test func selectVideoTrackViaPluginWithHLSStream() async throws {
    // TODO(stuartmorgan): Add more use of protocols in FVPVideoPlayer so that this test
    // can use a fake item/asset instead of loading an actual remote asset.
    let realObjectFactory = FVPDefaultAVFactory()
    let videoPlayerPlugin = try createInitializedPlugin(avFactory: realObjectFactory)

    var error: FlutterError?
    // Use HLS stream which supports adaptive bitrate
    let identifiers = try videoPlayerPlugin.createTexturePlayer(
      options: CreationOptions(uri: hlsTestURI, httpHeaders: [:]))

    let player = videoPlayerPlugin.playersByIdentifier[identifiers.playerId] as! FVPVideoPlayer
    #expect(player != nil)

    // Wait for player item to become ready
    let item = try #require(player.player.currentItem)
    try await waitForPlayerItemStatus(item, state: .readyToPlay)

    // Test setting a specific bitrate
    player.selectVideoTrack(withBitrate: 1_000_000, error: &error)
    #expect(error == nil)
    #expect(player.player.currentItem?.preferredPeakBitRate == 1_000_000)

    // Test setting auto quality
    player.selectVideoTrack(withBitrate: 0, error: &error)
    #expect(error == nil)
    #expect(player.player.currentItem?.preferredPeakBitRate == 0)

    player.disposeWithError(&error)
  }

  @Test func validFrameDurationWithPositiveTime() {
    let duration = CMTimeMake(value: 1, timescale: 30)
    #expect(FVPFrameDurationIsValid(duration))
  }

  @Test func validFrameDurationWithZeroTime() {
    #expect(!FVPFrameDurationIsValid(CMTime.zero))
  }

  @Test func validFrameDurationWithInvalidTime() {
    #expect(!FVPFrameDurationIsValid(CMTime.invalid))
  }

  @Test func validFrameDurationWithNegativeTime() {
    let duration = CMTimeMake(value: -1, timescale: 30)
    #expect(!FVPFrameDurationIsValid(duration))
  }

  @Test func validFrameDurationWithPositiveInfinity() {
    #expect(!FVPFrameDurationIsValid(CMTime.positiveInfinity))
  }

  @Test func validFrameDurationWithIndefinite() {
    #expect(!FVPFrameDurationIsValid(CMTime.indefinite))
  }

  // MARK: - Helper Methods

  /// Creates a plugin with the given dependencies, and default stubs for any that aren't provided,
  /// then initializes it.
  private func createInitializedPlugin(
    avFactory: FVPAVFactory = StubFVPAVFactory(),
    displayLinkFactory: DisplayLinkFactory = StubFVPDisplayLinkFactory(),
    binaryMessenger: FlutterBinaryMessenger = StubBinaryMessenger(),
    textureRegistry: FlutterTextureRegistry = TestTextureRegistry(),
    viewProvider: FVPViewProvider = StubViewProvider(),
    assetProvider: FVPAssetProvider = StubAssetProvider()
  ) throws -> VideoPlayerPlugin {
    let plugin = VideoPlayerPlugin(
      avFactory: avFactory,
      displayLinkFactory: displayLinkFactory,
      binaryMessenger: binaryMessenger,
      textureRegistry: textureRegistry,
      viewProvider: viewProvider,
      assetProvider: assetProvider)
    try plugin.initialize()
    return plugin
  }

  private func playerItem(with url: URL, factory: FVPAVFactory) -> FVPAVPlayerItem {
    let asset = factory.urlAsset(with: url, options: nil)
    return factory.playerItem(with: asset)
  }

  private func waitForPlayerItemStatus(_ item: AVPlayerItem, state: AVPlayerItem.Status)
    async
    throws
  {
    try await withCheckedThrowingContinuation { continuation in
      // Check whether it already has the desired status.
      if item.status == state {
        continuation.resume()
        return
      }

      if item.status == .failed {
        continuation.resume(throwing: item.error ?? NSError(domain: "VideoPlayerTests", code: 1))
        return
      }

      // If not, wait for that status. The observation token must be retained until the callback
      // fires; otherwise KVO unregisters immediately and the continuation is never resumed.
      var observation: NSKeyValueObservation?
      observation = item.observe(\.status, options: [.initial, .new]) { observedItem, _ in
        if observedItem.status == state {
          observation?.invalidate()
          observation = nil
          continuation.resume()
        } else if observedItem.status == .failed {
          observation?.invalidate()
          observation = nil
          continuation.resume(
            throwing: observedItem.error ?? NSError(domain: "VideoPlayerTests", code: 1))
        }
      }
    }
  }

  private func waitUntil(_ condition: () -> Bool) async throws {
    for _ in 0..<200 where !condition() {
      try await Task.sleep(nanoseconds: 50_000_000)
    }
    try #require(condition())
  }

  // TODO(stuartmorgan): Remove this in favor of just `await player.seek(...)` once
  // Pigeon is generating Swift 6-friendly output. Currently using the automatic async
  // conversion generates warnings due to the lack of concurrency annotations
  // ("non-sendable type 'FlutterError?' returned by implicitly asynchronous call to
  // nonisolated function cannot cross actor boundary").
  private func asyncSeekTo(player: FVPVideoPlayer, time: Int) async {
    await withCheckedContinuation { continuation in
      player.seek(to: time) { error in
        #expect(error == nil)
        continuation.resume()
      }
    }
  }
}
