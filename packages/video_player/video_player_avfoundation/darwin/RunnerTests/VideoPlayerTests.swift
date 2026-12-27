// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

import AVFoundation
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
    cacheManager.preloadURL(hlsTestURI, segmentCount: 1, httpHeaders: [:]) { _ in
      preloadCompleted = true
    }
    #expect(preloadCompleted)

    startQueue.resume()
    startQueue.sync {}
    // Not on the Wi-Fi address, which goes away with the Wi-Fi.
    #expect(cacheManager.resolvedURL(for: url).host == "127.0.0.1")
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
        cacheManager.preloadURL(url, segmentCount: 1, httpHeaders: [:]) {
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
      cacheManager.preloadURL(url, segmentCount: 1, httpHeaders: [:]) { _ in }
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
        0.1, "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000\n720p/\(name)_720.m3u8\n"
      ),
      "\(clip)/720p/\(name)_720.m3u8": (
        0,
        "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\n\(name)_720_00001.ts\n#EXT-X-ENDLIST\n"
      ),
      segment: (0.05, contents),
    ])
    let url = "http://127.0.0.1:\(origin.port)\(clip)/\(name).m3u8"
    let blocks = stride(from: 0, to: size, by: 1_048_576)
    let storedBytes = SJMediaCacheServer.shared().countOfBytesAllCaches

    let asked = try await requests { _ in
      cacheManager.preloadURL(url, segmentCount: 0, httpHeaders: [:]) { #expect($0 == nil) }
      try await waitUntil {
        origin.requestedPaths.lines.filter { $0 == segment }.count >= Array(blocks).count
      }
    }
    #expect(
      asked == [
        "\(clip)/\(name).m3u8",
        "\(clip)/720p/\(name)_720.m3u8", "\(segment) bytes=0-0",
        "\(clip)/\(name)_720.m3u8", "\(clip)/\(name)_720_00001.ts bytes=0-0",
      ] + blocks.dropFirst().map { "\(segment) bytes=\($0)-\($0)" })
    #expect(SJMediaCacheServer.shared().countOfBytesAllCaches == storedBytes)

    let loaded = try await requests { _ in
      let error: Error? = await withCheckedContinuation { continuation in
        cacheManager.preloadURL(url, segmentCount: 1, httpHeaders: [:]) {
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
    // One byte of each block for the tile, then each block.
    #expect(origin.requestedPaths.lines.filter { $0 == segment }.count == 2 * Array(blocks).count)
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
