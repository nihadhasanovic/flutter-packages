// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

import AVFoundation
import Network
import Testing
#if canImport(video_player_avfoundation_objc)
  import video_player_avfoundation_objc
#endif

@testable import video_player_avfoundation

#if os(iOS)
  import Flutter
  import UIKit
#else
  import FlutterMacOS
#endif

/// An AVPlayer subclass that records method call parameters for inspection.
// TODO(stuartmorgan): Replace with a protocol like the other classes.
@MainActor final class InspectableAVPlayer: AVPlayer {
  private(set) nonisolated(unsafe) var beforeTolerance: NSNumber?
  private(set) nonisolated(unsafe) var afterTolerance: NSNumber?
  private(set) nonisolated(unsafe) var lastSeekTime: CMTime = .invalid

  override func seek(
    to time: CMTime,
    toleranceBefore: CMTime,
    toleranceAfter: CMTime,
    completionHandler: @escaping @Sendable (Bool) -> Void
  ) {
    beforeTolerance = NSNumber(value: toleranceBefore.value)
    afterTolerance = NSNumber(value: toleranceAfter.value)
    lastSeekTime = time
    super.seek(
      to: time, toleranceBefore: toleranceBefore, toleranceAfter: toleranceAfter,
      completionHandler: completionHandler)
  }
}

/// Notes the rates of the starts that were set for a moment.
final class TimedStartPlayer: AVPlayer, @unchecked Sendable {
  private(set) var timedStarts: [Float] = []

  override func setRate(_ rate: Float, time itemTime: CMTime, atHostTime hostClockTime: CMTime) {
    timedStarts.append(rate)
    super.setRate(rate, time: itemTime, atHostTime: hostClockTime)
  }
}

/// A player in a state of its own, whatever it is asked.
final class PlayerInState: AVPlayer, @unchecked Sendable {
  private let state: AVPlayer.TimeControlStatus
  init(_ state: AVPlayer.TimeControlStatus, playerItem: AVPlayerItem) {
    self.state = state
    super.init()
    replaceCurrentItem(with: playerItem)
  }
  override var timeControlStatus: AVPlayer.TimeControlStatus { state }
}

/// A video whose loaded ranges AVPlayer has not renewed yet.
final class ItemWithoutLoadedRanges: AVPlayerItem, @unchecked Sendable {
  var keepsUp = false
  override var loadedTimeRanges: [NSValue] { [] }
  override var isPlaybackLikelyToKeepUp: Bool { keepsUp }
}

final class TestAsset: NSObject, FVPAVAsset {
  let duration: CMTime
  let tracks: [AVAssetTrack]?

  var loadedTracksAsynchronously = false

  init(duration: CMTime = CMTime.zero, tracks: [AVAssetTrack]? = nil) {
    self.duration = duration
    self.tracks = tracks
    super.init()
  }

  func statusOfValue(forKey key: String, error outError: NSErrorPointer) -> AVKeyValueStatus {
    return tracks == nil ? .loading : .loaded
  }

  func loadValuesAsynchronously(forKeys keys: [String], completionHandler handler: (() -> Void)?) {
    handler?()
  }

  @available(macOS 12.0, iOS 15.0, *)
  func loadTracks(
    withMediaType mediaType: AVMediaType,
    completionHandler: @escaping ([AVAssetTrack]?, Error?) -> Void
  ) {
    loadedTracksAsynchronously = true
    completionHandler(tracks, nil)
  }

  func tracks(withMediaType mediaType: AVMediaType) -> [AVAssetTrack] {
    return tracks ?? []
  }

  func setResourceLoaderDelegate(_ delegate: AVAssetResourceLoaderDelegate) {}
}

/// The item of a video of 20 s that started low, which holds it twice.
final class TwoRoundItem: AVPlayerItem, @unchecked Sendable {
  /// Where its media starts the second round: later than the video's length, or earlier.
  var secondRoundStart = 20.5
  weak var player: AVPlayer?
  /// Where in the second round it was sent by date.
  private(set) var secondRoundPosition: Double?
  private var loadedRange = CMTimeRange.zero

  static func make() throws -> TwoRoundItem {
    let video = AVMutableComposition()
    let track = video.addMutableTrack(
      withMediaType: .video, preferredTrackID: kCMPersistentTrackID_Invalid)
    track?.insertEmptyTimeRange(
      CMTimeRange(start: .zero, duration: CMTime(value: 40, timescale: 1)))
    return TwoRoundItem(asset: video, automaticallyLoadedAssetKeys: nil)
  }

  override var status: AVPlayerItem.Status { .readyToPlay }
  override var duration: CMTime { CMTime(seconds: secondRoundStart + 20, preferredTimescale: 1000) }
  override var loadedTimeRanges: [NSValue] { [NSValue(timeRange: loadedRange)] }

  func load(_ seconds: ClosedRange<Double>) {
    willChangeValue(forKey: "loadedTimeRanges")
    loadedRange = CMTimeRange(
      start: CMTime(seconds: seconds.lowerBound, preferredTimescale: 1000),
      end: CMTime(seconds: seconds.upperBound, preferredTimescale: 1000))
    didChangeValue(forKey: "loadedTimeRanges")
  }

  override func currentTime() -> CMTime { player?.currentTime() ?? .zero }

  override func currentDate() -> Date? {
    guard let seconds = player?.currentTime().seconds else { return nil }
    return Date(
      timeIntervalSinceReferenceDate: seconds < secondRoundStart
        ? 3_600 + seconds : 86_400 + seconds - secondRoundStart)
  }

  override func seek(to date: Date, completionHandler: ((Bool) -> Void)?) -> Bool {
    secondRoundPosition = date.timeIntervalSinceReferenceDate - 86_400
    completionHandler?(true)
    return true
  }
}

/// A player whose time is set.
final class SetTimePlayer: AVPlayer, @unchecked Sendable {
  var seconds = 0.0
  private(set) var seekTime: CMTime?
  /// What the player does once it has played to a time.
  private(set) var boundary: (seconds: Double, block: () -> Void)?
  private var isOnReceiver = false

  override func currentTime() -> CMTime { CMTime(seconds: seconds, preferredTimescale: 1000) }

  override func addBoundaryTimeObserver(
    forTimes times: [NSValue], queue: DispatchQueue?, using block: @escaping @Sendable () -> Void
  ) -> Any {
    boundary = (times[0].timeValue.seconds, block)
    return NSObject()
  }

  override func removeTimeObserver(_ observer: Any) { boundary = nil }

  override var isExternalPlaybackActive: Bool { isOnReceiver }

  override func seek(
    to time: CMTime, toleranceBefore: CMTime, toleranceAfter: CMTime,
    completionHandler: @escaping @Sendable (Bool) -> Void
  ) {
    seekTime = time
    completionHandler(true)
  }

  func startExternalPlayback() {
    willChangeValue(forKey: "externalPlaybackActive")
    isOnReceiver = true
    didChangeValue(forKey: "externalPlaybackActive")
  }
}

/// A player whose video an AirPlay receiver plays once `startExternalPlayback` was called.
final class ExternalPlaybackPlayer: AVPlayer {
  private var isOnReceiver = false
  override var isExternalPlaybackActive: Bool { isOnReceiver }

  func startExternalPlayback() {
    willChangeValue(forKey: "externalPlaybackActive")
    isOnReceiver = true
    didChangeValue(forKey: "externalPlaybackActive")
  }
}

final class StubPlayerItem: NSObject, FVPAVPlayerItem {
  let asset: FVPAVAsset
  var videoComposition: AVVideoComposition?

  init(asset: FVPAVAsset = TestAsset()) {
    self.asset = asset
    super.init()
  }
}

final class StubBinaryMessenger: NSObject, FlutterBinaryMessenger {
  func send(onChannel channel: String, message: Data?) {}
  func send(
    onChannel channel: String,
    message: Data?,
    binaryReply callback: FlutterBinaryReply? = nil
  ) {}
  func setMessageHandlerOnChannel(
    _ channel: String,
    binaryMessageHandler handler: FlutterBinaryMessageHandler? = nil
  ) -> FlutterBinaryMessengerConnection {
    return 0
  }
  func cleanUpConnection(_ connection: FlutterBinaryMessengerConnection) {}
}

final class TestTextureRegistry: NSObject, FlutterTextureRegistry {
  private(set) var registeredTexture = false
  private(set) var unregisteredTexture = false
  private(set) var textureFrameAvailableCount = 0

  func register(_ texture: FlutterTexture) -> Int64 {
    registeredTexture = true
    return 1
  }

  func unregisterTexture(_ textureId: Int64) {
    if textureId != 1 {
      Issue.record("Unregistering texture with wrong ID")
    }
    unregisteredTexture = true
  }

  func textureFrameAvailable(_ textureId: Int64) {
    if textureId != 1 {
      Issue.record("Texture frame available with wrong ID")
    }
    textureFrameAvailableCount += 1
  }
}

final class StubViewProvider: NSObject, FVPViewProvider {
  #if os(iOS)
    var viewController: UIViewController?
    init(viewController: UIViewController? = nil) {
      self.viewController = viewController
      super.init()
    }
  #else
    var view: NSView?
    init(view: NSView? = nil) {
      self.view = view
      super.init()
    }
  #endif
}

final class StubAssetProvider: NSObject, FVPAssetProvider {
  func lookupKey(forAsset asset: String) -> String? {
    return asset
  }

  func lookupKey(forAsset asset: String, fromPackage package: String) -> String? {
    return asset
  }
}

final class TestPixelBufferSource: NSObject, FVPPixelBufferSource {
  var pixelBuffer: CVPixelBuffer?
  let videoOutput: AVPlayerItemVideoOutput

  override init() {
    videoOutput = AVPlayerItemVideoOutput(pixelBufferAttributes: [
      kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
      kCVPixelBufferIOSurfacePropertiesKey as String: [:] as [String: String],
    ])
    super.init()
  }

  func itemTime(forHostTime hostTimeInSeconds: CFTimeInterval) -> CMTime {
    return CMTimeMakeWithSeconds(hostTimeInSeconds, preferredTimescale: 1000)
  }

  func hasNewPixelBuffer(forItemTime itemTime: CMTime) -> Bool {
    return pixelBuffer != nil
  }

  func copyPixelBuffer(
    forItemTime itemTime: CMTime,
    itemTimeForDisplay: UnsafeMutablePointer<CMTime>?
  ) -> CVPixelBuffer? {
    let buffer = pixelBuffer
    // Ownership is transferred to the caller.
    pixelBuffer = nil
    return buffer
  }
}

#if os(iOS)
  final class TestAudioSession: NSObject, FVPAVAudioSession {
    var category: AVAudioSession.Category = .ambient
    var categoryOptions: AVAudioSession.CategoryOptions = []
    private(set) var setCategoryCalled = false

    func setCategory(
      _ category: AVAudioSession.Category,
      with options: AVAudioSession.CategoryOptions
    ) throws {
      setCategoryCalled = true
      self.category = category
      self.categoryOptions = options
    }
  }
#endif

final class StubFVPAVFactory: NSObject, FVPAVFactory {
  let player: AVPlayer
  let playerItem: FVPAVPlayerItem
  let pixelBufferSource: FVPPixelBufferSource?
  private(set) var lastOutputSettings: [String: Any]?
  #if os(iOS)
    var audioSession: FVPAVAudioSession
  #endif

  init(
    player: AVPlayer? = nil,
    playerItem: FVPAVPlayerItem? = nil,
    pixelBufferSource: FVPPixelBufferSource? = nil
  ) {
    let dummyURL = URL(string: "https://flutter.dev")!
    self.player =
      player
      ?? AVPlayer(playerItem: AVPlayerItem(url: dummyURL))
    self.playerItem = playerItem ?? StubPlayerItem()
    self.pixelBufferSource = pixelBufferSource
    #if os(iOS)
      self.audioSession = TestAudioSession()
    #endif
    super.init()
  }

  func urlAsset(with url: URL, options: [String: Any]?) -> FVPAVAsset {
    return playerItem.asset
  }

  func playerItem(with asset: FVPAVAsset) -> FVPAVPlayerItem {
    return playerItem
  }

  func player(with playerItem: FVPAVPlayerItem) -> AVPlayer {
    return self.player
  }

  func videoOutput(outputSettings: [String: Any]) -> FVPPixelBufferSource {
    lastOutputSettings = outputSettings
    return pixelBufferSource ?? TestPixelBufferSource()
  }

  #if os(iOS)
    func sharedAudioSession() -> FVPAVAudioSession {
      return audioSession
    }
  #endif
}

final class StubFVPDisplayLink: NSObject, FVPDisplayLink {
  var running: Bool = false
  var duration: CFTimeInterval {
    return 1.0 / 60.0
  }
}

/// Holds its callback strongly, as a CADisplayLink holds its target.
final class CallbackHoldingDisplayLink: NSObject, FVPDisplayLink {
  let callback: () -> Void
  var running: Bool = false
  var duration: CFTimeInterval {
    return 1.0 / 60.0
  }

  init(callback: @escaping () -> Void) {
    self.callback = callback
  }
}

final class CallbackHoldingDisplayLinkFactory: DisplayLinkFactory {
  private(set) weak var lastDisplayLink: CallbackHoldingDisplayLink?

  func displayLink(
    with viewProvider: FVPViewProvider,
    callback: @escaping () -> Void
  ) -> FVPDisplayLink {
    let displayLink = CallbackHoldingDisplayLink(callback: callback)
    lastDisplayLink = displayLink
    return displayLink
  }
}

final class StubFVPDisplayLinkFactory: DisplayLinkFactory {
  let displayLink = StubFVPDisplayLink()
  var fireDisplayLink: (() -> Void)?

  func displayLink(
    with viewProvider: FVPViewProvider,
    callback: @escaping () -> Void
  ) -> FVPDisplayLink {
    fireDisplayLink = callback
    return displayLink
  }
}

final class StubEventListener: NSObject, FVPVideoEventListener {
  var onInitialized: (() -> Void)?
  private(set) var initializationDuration: Int64 = 0
  private(set) var initializationSize: CGSize = .zero
  private(set) var bufferRegions: [[NSNumber]] = []
  private(set) var isCompleted = false

  init(onInitialized: (() -> Void)? = nil) {
    self.onInitialized = onInitialized
    super.init()
  }

  func videoPlayerDidComplete() { isCompleted = true }
  func videoPlayerDidEndBuffering() {}
  func videoPlayerDidError(withMessage errorMessage: String) {}
  func videoPlayerDidInitialize(withDuration duration: Int64, size: CGSize) {
    onInitialized?()
    initializationDuration = duration
    initializationSize = size
  }
  func videoPlayerDidSetPlaying(_ playing: Bool) {}
  func videoPlayerDidStartBuffering() {}
  func videoPlayerDidUpdateBufferRegions(_ regions: [[NSNumber]]!) { bufferRegions = regions }
  func videoPlayerWasDisposed() {}
}

/// A finished download of the cache server.
final class StubDownload: URLSessionDataTask, @unchecked Sendable {
  private let request: URLRequest
  private let byteCount: Int64
  override var originalRequest: URLRequest? { request }
  override var countOfBytesReceived: Int64 { byteCount }
  override var error: Error? { nil }

  init(request: URLRequest, byteCount: Int64) {
    self.request = request
    self.byteCount = byteCount
  }
}

final class StubDownloadMetrics: URLSessionTaskMetrics, @unchecked Sendable {
  private let seconds: TimeInterval
  override var taskInterval: DateInterval { DateInterval(start: .now, duration: seconds) }
  override var transactionMetrics: [URLSessionTaskTransactionMetrics] { [] }

  init(seconds: TimeInterval) {
    self.seconds = seconds
  }
}

final class StubTexture: NSObject, FlutterTexture {
  func copyPixelBuffer() -> Unmanaged<CVPixelBuffer>? {
    return nil
  }
}

/// Keeps lines that come from any thread.
final class LineLog: @unchecked Sendable {
  private let lock = NSLock()
  private var kept: [String] = []
  var lines: [String] { lock.withLock { kept } }
  func add(_ line: String) { lock.withLock { kept.append(line) } }
}

/// Opens a connection to a server of this process, and leaves it.
func connect(to port: UInt16) {
  let connection = NWConnection(
    host: "127.0.0.1", port: NWEndpoint.Port(rawValue: port)!, using: .tcp)
  connection.start(queue: .global())
  DispatchQueue.global().asyncAfter(deadline: .now() + 1) { connection.cancel() }
}

/// A server on this device, which answers the requests for the paths in `answers`, or for a range of
/// them, each after its delay in seconds.
final class StubServer {
  let requestedPaths = LineLog()
  let port: UInt16
  private let listener: NWListener

  init(answers: [String: (delay: Double, body: String)] = [:]) throws {
    let parameters = NWParameters.tcp
    parameters.requiredInterfaceType = .loopback
    listener = try NWListener(using: parameters)
    listener.newConnectionHandler = { [requestedPaths] connection in
      connection.start(queue: .global())
      connection.receive(minimumIncompleteLength: 1, maximumLength: 65_536) { data, _, _, _ in
        let request = String(decoding: data ?? Data(), as: UTF8.self)
        let words = request.split(separator: " ")
        let path = words.count > 1 ? String(words[1]) : ""
        requestedPaths.add(path)
        guard let answer = answers[path] else { return }
        var status = "200 OK"
        var body = Data(answer.body.utf8)
        let range = request.components(separatedBy: "\r\n").first { $0.hasPrefix("Range: bytes=") }
        if let bounds = range?.dropFirst(13).split(separator: "-").compactMap({ Int($0) }),
          let start = bounds.first
        {
          let size = body.count
          let end = min(bounds.count > 1 ? bounds[1] : size, size - 1)
          body = start < size ? body[start...end] : Data()
          status =
            start < size
            ? "206 Partial Content\r\nContent-Range: bytes \(start)-\(end)/\(size)"
            : "416 Range Not Satisfiable\r\nContent-Range: bytes */\(size)"
        }
        let head =
          "HTTP/1.1 \(status)\r\nContent-Length: \(body.count)\r\nConnection: close\r\n\r\n"
        DispatchQueue.global().asyncAfter(deadline: .now() + answer.delay) { [body] in
          connection.send(
            content: Data(head.utf8) + body, contentContext: .finalMessage,
            completion: .contentProcessed { _ in })
        }
      }
    }
    let listens = DispatchSemaphore(value: 0)
    listener.stateUpdateHandler = { if $0 == .ready { listens.signal() } }
    listener.start(queue: .global())
    listens.wait()
    port = try #require(listener.port).rawValue
  }

  deinit { listener.cancel() }
}

/// A prefetch whose cancel blocks, as one that meets a finishing download does.
final class BlockedPrefetchTask: NSObject, @unchecked Sendable {
  let cancelStarted = DispatchSemaphore(value: 0)
  let unblock = DispatchSemaphore(value: 0)
  private(set) var cancelledOnMainThread = false

  @objc func cancel() {
    cancelledOnMainThread = Thread.isMainThread
    cancelStarted.signal()
    // Bounded, so that a cancel on the main thread fails the test rather than hang it.
    _ = unblock.wait(timeout: .now() + 2)
  }
}
