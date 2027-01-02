// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

import AVFoundation

#if os(iOS)
  import Flutter
#elseif os(macOS)
  import FlutterMacOS
#else
  #error("Unsupported platform.")
#endif

#if canImport(video_player_avfoundation_objc)
  import video_player_avfoundation_objc
#endif

// Protocol for an display link factory. Used for injecting display links in tests.
protocol DisplayLinkFactory {
  func displayLink(
    with viewProvider: FVPViewProvider,
    callback: @escaping () -> Void
  ) -> FVPDisplayLink
}

/// Non-test implementation of the display link factory.
final class DefaultDisplayLinkFactory: DisplayLinkFactory {
  func displayLink(
    with viewProvider: FVPViewProvider,
    callback: @escaping () -> Void
  ) -> FVPDisplayLink {
    #if os(iOS)
      return FVPCADisplayLink(viewProvider: viewProvider, callback: callback)
    #elseif os(macOS)
      if #available(macOS 14.0, *) {
        return FVPCADisplayLink(viewProvider: viewProvider, callback: callback)
      }
      return FVPCoreVideoDisplayLink(viewProvider: viewProvider, callback: callback)
    #endif
  }
}

/// Non-test implementation of FVPAssetProvider, wrapping a Flutter plugin
/// registrar.
final class DefaultAssetProvider: NSObject, FVPAssetProvider {
  private weak var registrar: FlutterPluginRegistrar?

  init(registrar: FlutterPluginRegistrar) {
    self.registrar = registrar
    super.init()
  }

  func lookupKey(forAsset asset: String) -> String? {
    return registrar?.lookupKey(forAsset: asset)
  }

  func lookupKey(forAsset asset: String, fromPackage package: String) -> String? {
    return registrar?.lookupKey(forAsset: asset, fromPackage: package)
  }
}

public final class VideoPlayerPlugin: NSObject, FlutterPlugin, AVFoundationVideoPlayerApi {
  private let binaryMessenger: FlutterBinaryMessenger
  private let textureRegistry: FlutterTextureRegistry
  private let displayLinkFactory: DisplayLinkFactory
  private let avFactory: FVPAVFactory
  private let viewProvider: FVPViewProvider
  private let assetProvider: FVPAssetProvider
  private var nextPlayerIdentifier: Int64 = 1
  var playersByIdentifier: [Int64: FVPVideoPlayer] = [:]
  // Owns the SJMediaCacheServer-backed HTTP(S)/HLS proxy caching integration; see
  // FVPVideoPlayerCacheManager for why that dependency is kept out of this Swift file. One for all
  // engines, as the server is: a background task's engine took the server's handlers over, and once
  // it ended nobody chose a video's quality or loaded ahead until the app was restarted.
  private static let sharedCacheManager = VideoPlayerCacheManager()
  let cacheManager = VideoPlayerPlugin.sharedCacheManager
  // Answers the app's playback metrics queries; see PlaybackMetrics.
  private var metricsChannel: FlutterMethodChannel?
  #if os(iOS)
    // AVAudioSession reads and writes are synchronous calls to the audio server, and one waits for
    // another that is running. setMixWithOthers comes with every player's initialize, which blocked
    // the main thread for 20 to 70 ms while reels were swiped (iPhone 13), so they run here. Serial,
    // so requests apply in the order they were made.
    let audioSessionQueue = DispatchQueue(label: "dev.flutter.video_player.audio_session")
  #endif

  public static func register(with registrar: FlutterPluginRegistrar) {
    let instance = VideoPlayerPlugin(registrar: registrar)
    // Publish the instance so that it receives detachFromEngine.
    registrar.publish(instance)

    #if os(iOS)
      let messenger = registrar.messenger()
    #else
      let messenger = registrar.messenger
    #endif
    let factory = NativeVideoViewFactory(
      messenger: messenger,
      playerByIdentifierProvider: {
        [weak instance] (playerIdentifier: Int64) -> FVPVideoPlayer? in
        return instance?.playersByIdentifier[playerIdentifier]
      }
    )
    registrar.register(factory, withId: "plugins.flutter.dev/video_player_ios")

    AVFoundationVideoPlayerApiSetup.setUp(binaryMessenger: messenger, api: instance)

    let metricsChannel = FlutterMethodChannel(
      name: "buzzer/video_player_metrics", binaryMessenger: messenger)
    metricsChannel.setMethodCallHandler { [weak instance] call, result in
      guard let instance = instance else {
        result(nil)
        return
      }
      instance.handleMetricsCall(call, result: result)
    }
    instance.metricsChannel = metricsChannel
  }

  /// Playback metrics for the app's developer tools. Read-only.
  private func handleMetricsCall(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
    let arguments = call.arguments as? [String: Any]
    switch call.method {
    case "version":
      result(PlaybackMetrics.apiVersion)
    case "transferStats":
      guard let string = arguments?["url"] as? String, let url = URL(string: string) else {
        result(nil)
        return
      }
      result(PlaybackMetrics.shared.transferStats(for: url))
    case "playerStats":
      guard let id = (arguments?["playerId"] as? NSNumber)?.int64Value,
        let item = playersByIdentifier[id]?.player.currentItem
      else {
        result(nil)
        return
      }
      // accessLog is a synchronous round trip to the media server, which blocked the main thread
      // for tens of milliseconds while the feed was setting up players. Read it off the main
      // thread; the result has to be sent from the main thread.
      let presentationSize = item.presentationSize
      Self.accessLogQueue.async {
        let stats = Self.playerStats(of: item, presentationSize: presentationSize)
        DispatchQueue.main.async { result(stats) }
      }
    default:
      result(FlutterMethodNotImplemented)
    }
  }

  private static let accessLogQueue = DispatchQueue(
    label: "io.flutter.video_player.metrics_access_log", qos: .utility)

  /// The current variant, from the item's presentation size and access log, and totals over the
  /// access log. Each access log event covers one variant (or a seek).
  private static func playerStats(of item: AVPlayerItem, presentationSize: CGSize) -> [String: Any]
  {
    var stats: [String: Any] = [
      "width": Int(presentationSize.width),
      "height": Int(presentationSize.height),
      "firstFrameEpochMs": -1,
    ]
    let events = item.accessLog()?.events ?? []
    guard let last = events.last else { return stats }
    var readBytes: Int64 = 0
    var droppedFrames = 0
    var stalls = 0
    var loads = 0
    var formatChanges = 0
    var previousBitrate: Double?
    for event in events {
      readBytes += event.numberOfBytesTransferred
      droppedFrames += max(0, event.numberOfDroppedVideoFrames)
      stalls += max(0, event.numberOfStalls)
      loads += max(0, event.numberOfMediaRequests)
      if let previous = previousBitrate, previous != event.indicatedBitrate {
        formatChanges += 1
      }
      previousBitrate = event.indicatedBitrate
    }
    stats["bitrate"] = last.indicatedBitrate > 0 ? Int(last.indicatedBitrate) : -1
    stats["averageBitrate"] =
      last.averageVideoBitrate > 0 ? Int(last.averageVideoBitrate) : -1
    stats["bandwidthEstimate"] = last.observedBitrate > 0 ? Int(last.observedBitrate) : -1
    stats["readBytes"] = readBytes
    stats["droppedFrames"] = droppedFrames
    stats["stalls"] = stalls
    stats["loads"] = loads
    stats["formatChanges"] = formatChanges
    stats["startupMs"] =
      events[0].startupTime > 0 ? Int(events[0].startupTime * 1000) : -1
    return stats
  }

  convenience init(registrar: FlutterPluginRegistrar) {
    #if os(iOS)
      let messenger = registrar.messenger()
      let textures = registrar.textures()
    #else
      let messenger = registrar.messenger
      let textures = registrar.textures
    #endif
    self.init(
      avFactory: FVPDefaultAVFactory(),
      displayLinkFactory: DefaultDisplayLinkFactory(),
      binaryMessenger: messenger,
      textureRegistry: textures,
      viewProvider: FVPDefaultViewProvider(registrar: registrar),
      assetProvider: DefaultAssetProvider(registrar: registrar)
    )
  }

  init(
    avFactory: FVPAVFactory,
    displayLinkFactory: DisplayLinkFactory,
    binaryMessenger: FlutterBinaryMessenger,
    textureRegistry: FlutterTextureRegistry,
    viewProvider: FVPViewProvider,
    assetProvider: FVPAssetProvider
  ) {
    self.binaryMessenger = binaryMessenger
    self.textureRegistry = textureRegistry
    self.assetProvider = assetProvider
    self.viewProvider = viewProvider
    self.displayLinkFactory = displayLinkFactory
    self.avFactory = avFactory
    super.init()
  }

  public func detachFromEngine(for registrar: FlutterPluginRegistrar) {
    for player in playersByIdentifier.values {
      // Remove the channel and texture cleanup, and the event listener, to ensure that the player
      // doesn't message the engine that is no longer connected.
      player.onDisposed = nil
      player.eventListener = nil
      var error: FlutterError?
      player.disposeWithError(&error)
    }
    playersByIdentifier.removeAll()
    #if os(iOS)
      let messenger = registrar.messenger()
    #else
      let messenger = registrar.messenger
    #endif
    AVFoundationVideoPlayerApiSetup.setUp(binaryMessenger: messenger, api: nil)
    metricsChannel?.setMethodCallHandler(nil)
    metricsChannel = nil
  }

  func initialize() throws {
    #if os(iOS)
      // Allow audio playback when the Ring/Silent switch is set to silent
      let session = avFactory.sharedAudioSession()
      audioSessionQueue.async {
        upgradeAudioSessionCategory(
          session: session,
          requestedCategory: .playback,
          options: [],
          clearOptions: []
        )
      }
    #endif

    for player in playersByIdentifier.values {
      var error: FlutterError?
      player.disposeWithError(&error)
    }
    playersByIdentifier.removeAll()
  }

  func createPlatformViewPlayer(options params: CreationOptions) throws -> Int64 {
    let (item, lowStart) = try playerItem(with: params)
    let player = FVPVideoPlayer(playerItem: item, avFactory: avFactory, viewProvider: viewProvider)
    player.lowStart = lowStart
    applyBufferOptions(params.bufferOptions, to: player)
    return configurePlayer(player, extraDisposeHandler: nil)
  }

  func createTexturePlayer(options creationOptions: CreationOptions) throws -> TexturePlayerIds {
    let (item, lowStart) = try playerItem(with: creationOptions)
    let frameUpdater = FVPFrameUpdater(registry: textureRegistry)
    // Weak: the updater owns the display link, so a strong capture kept both alive after the
    // player was gone, with the CADisplayLink still registered in the main run loop.
    let displayLink = displayLinkFactory.displayLink(with: viewProvider) { [weak frameUpdater] in
      frameUpdater?.displayLinkFired()
    }

    let player = FVPTextureBasedVideoPlayer(
      playerItem: item,
      frameUpdater: frameUpdater,
      displayLink: displayLink,
      avFactory: avFactory,
      viewProvider: viewProvider
    )

    player.lowStart = lowStart
    applyBufferOptions(creationOptions.bufferOptions, to: player)

    let textureId = textureRegistry.register(player)
    player.setTextureIdentifier(textureId)

    let playerId = configurePlayer(player) { [weak self] in
      self?.textureRegistry.unregisterTexture(textureId)
    }

    return TexturePlayerIds(playerId: playerId, textureId: textureId)
  }

  func setMixWithOthers(_ mixWithOthers: Bool) throws {
    #if os(iOS)
      let session = avFactory.sharedAudioSession()
      audioSessionQueue.async {
        if mixWithOthers {
          upgradeAudioSessionCategory(
            session: session,
            requestedCategory: session.category,
            options: .mixWithOthers,
            clearOptions: []
          )
        } else {
          upgradeAudioSessionCategory(
            session: session,
            requestedCategory: session.category,
            options: [],
            clearOptions: .mixWithOthers
          )
        }
      }
    #endif
    // AVAudioSession doesn't exist on macOS, and audio always mixes, so just no-op.
  }

  func setCacheOptions(_ msg: CacheOptionsMessage) throws {
    cacheManager.setEnableCache(
      msg.enableCache,
      cacheDirectory: msg.cacheDirectory,
      maxCacheBytes: msg.maxCacheBytes,
      maxFileBytes: msg.maxFileBytes
    )
  }

  func preloadIntoCache(
    uri: String,
    segmentCount: Int64,
    httpHeaders: [String: String],
    startsLowOnSlowConnection: Bool,
    completion: @escaping (Result<Void, Error>) -> Void
  ) {
    cacheManager.preloadURL(
      uri, segmentCount: Int(segmentCount), httpHeaders: httpHeaders,
      startsLow: startsLowOnSlowConnection
    ) { error in
      if let error = error {
        completion(.failure(error))
      } else {
        completion(.success(()))
      }
    }
  }

  func cancelPreload(forURL uri: String) throws {
    cacheManager.cancelPreload(forURL: uri)
  }

  func fileURLForAsset(name asset: String, package: String?) throws -> String? {
    let resource =
      if let package = package {
        assetProvider.lookupKey(forAsset: asset, fromPackage: package)
      } else {
        assetProvider.lookupKey(forAsset: asset)
      }

    var path = Bundle.main.path(forResource: resource, ofType: nil)
    #if os(macOS)
      // See https://github.com/flutter/flutter/issues/135302
      // TODO(stuartmorgan): Remove this if the asset APIs are adjusted to work better for macOS.
      if path == nil, let resource = resource {
        path = URL(string: resource, relativeTo: Bundle.main.bundleURL)?.path
      }
    #endif

    guard let validPath = path else {
      return nil
    }
    return URL(fileURLWithPath: validPath).absoluteString
  }

  // MARK: - Private

  private func configurePlayer(
    _ player: FVPVideoPlayer,
    extraDisposeHandler: (() -> Void)?
  ) -> Int64 {
    let playerId = nextPlayerIdentifier
    nextPlayerIdentifier += 1
    playersByIdentifier[playerId] = player

    let channelSuffix = "\(playerId)"
    // Set up the player-specific API handler, and its onDispose unregistration.
    SetUpFVPVideoPlayerInstanceApiWithSuffix(binaryMessenger, player, channelSuffix)

    player.onDisposed = { [weak self] in
      guard let strongSelf = self else { return }
      SetUpFVPVideoPlayerInstanceApiWithSuffix(strongSelf.binaryMessenger, nil, channelSuffix)
      extraDisposeHandler?()
      strongSelf.playersByIdentifier.removeValue(forKey: playerId)
    }

    // Set up the event channel.
    let eventBridge = FVPEventBridge(
      messenger: binaryMessenger,
      channelName: "flutter.dev/videoPlayer/videoEvents\(channelSuffix)"
    )
    player.eventListener = eventBridge

    return playerId
  }

  private func applyBufferOptions(_ options: BufferOptionsMessage?, to player: FVPVideoPlayer) {
    guard let options else { return }
    if options.startsLowOnSlowConnection {
      player.cacheManager = cacheManager
    }
    player.configureBuffering(
      preloadForwardBufferDuration: TimeInterval(options.preferredForwardBufferDuration),
      automaticallyWaitsToMinimizeStalling: options.automaticallyWaitsToMinimizeStalling
    )
  }

  /// The item, and what serves its playlist if the video starts in its lowest quality. The player has
  /// to keep that.
  private func playerItem(with options: CreationOptions) throws -> (FVPAVPlayerItem, FVPLowStart?) {
    let headers = options.httpHeaders
    let itemOptions = headers.isEmpty ? nil : ["AVURLAssetHTTPHeaderFieldsKey": headers]
    guard let url = URL(string: options.uri) else {
      throw PigeonError(code: "video_player", message: "Invalid URI", details: nil)
    }
    // Swaps in the SJMediaCacheServer local proxy URL when cache is enabled for a cacheable
    // http(s) source; local file:// asset URLs are returned unchanged.
    let resolvedURL = cacheManager.resolvedURL(for: url)
    let startsLow = options.bufferOptions?.startsLowOnSlowConnection ?? false
    let lowStart =
      startsLow && headers.isEmpty
      ? cacheManager.lowStart(for: url, resolvedURL: resolvedURL) : nil
    let asset = avFactory.urlAsset(with: lowStart?.playlistURL ?? resolvedURL, options: itemOptions)
    if let lowStart {
      asset.setResourceLoaderDelegate(lowStart)
    }
    return (avFactory.playerItem(with: asset), lowStart)
  }
}

#if os(iOS)
  // This function, although slightly modified, is also in camera_avfoundation.
  // Both need to do the same thing and run on the same thread (for example main thread).
  // Do not overwrite PlayAndRecord with Playback which causes inability to record
  // audio, do not overwrite all options.
  // Only change category if it is considered an upgrade which means it can only enable
  // ability to play in silent mode or ability to record audio but never disables it,
  // that could affect other plugins which depend on this global state. Only change
  // category or options if there is change to prevent unnecessary lags and silence.
  private func upgradeAudioSessionCategory(
    session: FVPAVAudioSession,
    requestedCategory: AVAudioSession.Category,
    options: AVAudioSession.CategoryOptions,
    clearOptions: AVAudioSession.CategoryOptions
  ) {
    let playCategories: Set<AVAudioSession.Category> = [.playback, .playAndRecord]
    let recordCategories: Set<AVAudioSession.Category> = [.record, .playAndRecord]
    let requiredCategories: Set<AVAudioSession.Category> = [requestedCategory, session.category]

    let requiresPlay = !requiredCategories.isDisjoint(with: playCategories)
    let requiresRecord = !requiredCategories.isDisjoint(with: recordCategories)

    var finalCategory = requestedCategory
    if requiresPlay && requiresRecord {
      finalCategory = .playAndRecord
    } else if requiresPlay {
      finalCategory = .playback
    } else if requiresRecord {
      finalCategory = .record
    }

    let newOptions = session.categoryOptions.subtracting(clearOptions).union(options)

    if finalCategory == session.category && newOptions == session.categoryOptions {
      return
    }

    try? session.setCategory(finalCategory, with: newOptions)
  }
#endif
