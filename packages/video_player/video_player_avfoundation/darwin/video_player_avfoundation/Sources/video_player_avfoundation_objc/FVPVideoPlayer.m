// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#import "./include/video_player_avfoundation_objc/FVPVideoPlayer.h"
#import "./include/video_player_avfoundation_objc/FVPVideoPlayerCacheManager.h"
#import "./include/video_player_avfoundation_objc/FVPVideoPlayer_Internal.h"

#import <CoreMedia/CoreMedia.h>
#import <GLKit/GLKit.h>

#import "./include/video_player_avfoundation_objc/AVAssetTrackUtils.h"

static void *timeRangeContext = &timeRangeContext;
static void *statusContext = &statusContext;
static void *playbackLikelyToKeepUpContext = &playbackLikelyToKeepUpContext;
static void *rateContext = &rateContext;
static void *presentationSizeContext = &presentationSizeContext;
static void *externalPlaybackActiveContext = &externalPlaybackActiveContext;

/// Queue for reading AVPlayerItem.accessLog off the main thread.
static dispatch_queue_t FVPAccessLogQueue(void) {
  static dispatch_queue_t queue;
  static dispatch_once_t onceToken;
  dispatch_once(&onceToken, ^{
    queue = dispatch_queue_create(
        "io.flutter.video_player.access_log",
        dispatch_queue_attr_make_with_qos_class(DISPATCH_QUEUE_SERIAL, QOS_CLASS_UTILITY, 0));
  });
  return queue;
}

/// How far ahead a start is set. With less, the first picture or two were skipped.
static const NSTimeInterval FVPStartLeadTime = 0.07;

#if TARGET_OS_IOS
/// Seconds until the current output is heard: 0.01 for the speaker, more for Bluetooth and AirPlay.
static _Atomic NSTimeInterval FVPOutputLatency;

/// Keeps FVPOutputLatency up to date. Asking the audio session as a video starts blocked the main
/// thread for 26-66 ms.
static void FVPFollowOutputLatency(void) {
  static dispatch_once_t onceToken;
  dispatch_once(&onceToken, ^{
    dispatch_queue_t queue = dispatch_queue_create("video_player.output_latency", NULL);
    void (^update)(NSNotification *) = ^(NSNotification *notification) {
      dispatch_async(queue, ^{
        FVPOutputLatency = AVAudioSession.sharedInstance.outputLatency;
      });
    };
    [NSNotificationCenter.defaultCenter addObserverForName:AVAudioSessionRouteChangeNotification
                                                    object:nil
                                                     queue:nil
                                                usingBlock:update];
    update(nil);
  });
}
#endif

/// The key name for loading AVURLAsset variants property asynchronously.
/// Note: Apple does not provide a constant for this key.
/// AVURLAsset.variants is documented via Apple's current async-loading API docs:
/// https://developer.apple.com/documentation/avfoundation/avpartialasyncproperty/variants
static NSString *const kFVPAssetVariantsKey = @"variants";

/// Registers KVO observers on 'object' for each entry in 'observations', which must be a
/// dictionary mapping KVO keys to NSValue-wrapped context pointers.
///
/// This does not call any methods on 'observer', so is safe to call from 'observer's init.
static void FVPRegisterKeyValueObservers(NSObject *observer,
                                         NSDictionary<NSString *, NSValue *> *observations,
                                         NSObject *target) {
  // It is important not to use NSKeyValueObservingOptionInitial here, because that will cause
  // synchronous calls to 'observer', violating the requirement that this method does not call its
  // methods. If there are use cases for specific pieces of initial state, those should be handled
  // explicitly by the caller, rather than by adding initial-state KVO notifications here.
  for (NSString *key in observations) {
    [target addObserver:observer
             forKeyPath:key
                options:NSKeyValueObservingOptionNew
                context:observations[key].pointerValue];
  }
}

/// Registers KVO observers on 'object' for each entry in 'observations', which must be a
/// dictionary mapping KVO keys to NSValue-wrapped context pointers.
///
/// This should only be called to balance calls to FVPRegisterKeyValueObservers, as it is an
/// error to try to remove observers that are not currently set.
///
/// This does not call any methods on 'observer', so is safe to call from 'observer's dealloc.
static void FVPRemoveKeyValueObservers(NSObject *observer,
                                       NSDictionary<NSString *, NSValue *> *observations,
                                       NSObject *target) {
  for (NSString *key in observations) {
    [target removeObserver:observer forKeyPath:key];
  }
}

/// Returns a mapping of KVO keys to NSValue-wrapped observer context pointers for observations that
/// should be set for AVPlayer instances.
static NSDictionary<NSString *, NSValue *> *FVPGetPlayerObservations(void) {
  return @{
    @"rate" : [NSValue valueWithPointer:rateContext],
    @"externalPlaybackActive" : [NSValue valueWithPointer:externalPlaybackActiveContext],
  };
}

/// Returns a mapping of KVO keys to NSValue-wrapped observer context pointers for observations that
/// should be set for AVPlayerItem instances.
static NSDictionary<NSString *, NSValue *> *FVPGetPlayerItemObservations(void) {
  return @{
    @"loadedTimeRanges" : [NSValue valueWithPointer:timeRangeContext],
    @"status" : [NSValue valueWithPointer:statusContext],
    @"playbackLikelyToKeepUp" : [NSValue valueWithPointer:playbackLikelyToKeepUpContext],
    @"presentationSize" : [NSValue valueWithPointer:presentationSizeContext],
  };
}

@implementation FVPVideoPlayer {
  // Whether or not player and player item listeners have ever been registered.
  BOOL _listenersRegistered;
  // Set by configureBufferingWithPreloadForwardBufferDuration:...; until then AVFoundation's
  // defaults apply unchanged.
  BOOL _hasBufferConfiguration;
  NSTimeInterval _preloadForwardBufferDuration;
  // Whether a stalled video still waits for data.
  BOOL _isStalled;
  // Whether the playing video has played long enough for its full forward buffer.
  BOOL _hasPlayedPastStart;
  // Tells a start's ramp apart from the ramps of later starts.
  NSUInteger _startGeneration;
  // Seeks that have not ended yet.
  NSUInteger _seekCount;
  // Tells the end of the first round of a video that started low.
  id _firstRoundObserver;
}

- (instancetype)initWithPlayerItem:(NSObject<FVPAVPlayerItem> *)item
                         avFactory:(id<FVPAVFactory>)avFactory
                      viewProvider:(NSObject<FVPViewProvider> *)viewProvider
{
  self = [super init];
  NSAssert(self, @"super init cannot be nil");

  _viewProvider = viewProvider;

  NSObject<FVPAVAsset> *asset = item.asset;
  void (^assetCompletionHandler)(void) = ^{
    if ([asset statusOfValueForKey:@"tracks" error:nil] == AVKeyValueStatusLoaded) {
      void (^processVideoTracks)(NSArray<AVAssetTrack *> *) = ^(NSArray<AVAssetTrack *> *tracks) {
        if ([tracks count] > 0) {
          AVAssetTrack *videoTrack = tracks[0];
          void (^trackCompletionHandler)(void) = ^{
            if (self->_disposed) return;
            if ([videoTrack statusOfValueForKey:@"preferredTransform"
                                          error:nil] == AVKeyValueStatusLoaded) {
              // Rotate the video by using a videoComposition and the preferredTransform
              self->_preferredTransform = FVPGetStandardizedTrackTransform(
                  videoTrack.preferredTransform, videoTrack.naturalSize);
              // Do not use video composition when it is not needed.
              if (CGAffineTransformIsIdentity(self->_preferredTransform)) {
                return;
              }
              // Note:
              // https://developer.apple.com/documentation/avfoundation/avplayeritem/1388818-videocomposition
              // Video composition can only be used with file-based media and is not supported for
              // use with media served using HTTP Live Streaming.
              AVMutableVideoComposition *videoComposition =
                  [self videoCompositionWithTransform:self->_preferredTransform
                                                asset:asset
                                           videoTrack:videoTrack];
              item.videoComposition = videoComposition;
            }
          };
          [videoTrack loadValuesAsynchronouslyForKeys:@[ @"preferredTransform" ]
                                    completionHandler:trackCompletionHandler];
        }
      };

      // Use the new async API on iOS 15.0+/macOS 12.0+, fall back to deprecated API on older
      // versions
      if (@available(iOS 15.0, macOS 12.0, *)) {
        [asset loadTracksWithMediaType:AVMediaTypeVideo
                     completionHandler:^(NSArray<AVAssetTrack *> *_Nullable tracks,
                                         NSError *_Nullable error) {
                       if (error == nil && tracks != nil) {
                         processVideoTracks(tracks);
                       } else if (error != nil) {
                         NSLog(@"Error loading tracks: %@", error);
                       }
                     }];
      } else {
        // For older OS versions, use the deprecated API with warning suppression
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
        NSArray *tracks = [asset tracksWithMediaType:AVMediaTypeVideo];
#pragma clang diagnostic pop
        processVideoTracks(tracks);
      }
    }
  };

  _player = [avFactory playerWithPlayerItem:item];
  _player.actionAtItemEnd = AVPlayerActionAtItemEndNone;

#if TARGET_OS_IOS
  // Allow the video to follow an AirPlay route to an external device.
  //
  // allowsExternalPlayback already defaults to YES, but
  // usesExternalPlaybackWhileExternalScreenIsActive defaults to NO, so the
  // player deliberately keeps the picture on the device whenever an external
  // screen is active. The result is that selecting an AirPlay route changes the
  // audio route while the video stays on the phone and the TV only receives a
  // mirrored copy of the screen.
  //
  // Verified on an Apple TV: with both set, the receiver plays the stream
  // itself and the local surface is released.
  _player.allowsExternalPlayback = YES;
  _player.usesExternalPlaybackWhileExternalScreenIsActive = YES;
  FVPFollowOutputLatency();
#endif

  // Configure output. AVVideoColorPropertiesKey must be declared on the output settings (not on
  // pixel buffer attributes, where AVFoundation silently ignores it) so that HDR sources are
  // tone-mapped to BT.709 SDR for the Flutter texture.
  // See https://github.com/flutter/flutter/issues/91241
  NSDictionary *outputSettings = @{
    AVVideoColorPropertiesKey : @{
      AVVideoColorPrimariesKey : AVVideoColorPrimaries_ITU_R_709_2,
      AVVideoTransferFunctionKey : AVVideoTransferFunction_ITU_R_709_2,
      AVVideoYCbCrMatrixKey : AVVideoYCbCrMatrix_ITU_R_709_2,
    },
    (id)kCVPixelBufferPixelFormatTypeKey : @(kCVPixelFormatType_32BGRA),
    (id)kCVPixelBufferIOSurfacePropertiesKey : @{},
  };
  _pixelBufferSource = [avFactory videoOutputWithOutputSettings:outputSettings];
  // Added now rather than once the item is ready to play: on iOS 17+, adding an output to a ready
  // item makes AVFoundation reconfigure it and wait on the main thread for the player's command
  // queue, 20-45 ms while a video is starting.
  [_player.currentItem addOutput:_pixelBufferSource.videoOutput];

  [asset loadValuesAsynchronouslyForKeys:@[ @"tracks" ] completionHandler:assetCompletionHandler];

  return self;
}

- (void)dealloc {
  if (_listenersRegistered && !_disposed) {
    // If dispose was never called for some reason, remove observers to prevent crashes.
    FVPRemoveKeyValueObservers(self, FVPGetPlayerItemObservations(), _player.currentItem);
    FVPRemoveKeyValueObservers(self, FVPGetPlayerObservations(), _player);
    if (_firstRoundObserver != nil) {
      [_player removeTimeObserver:_firstRoundObserver];
    }
  }
}

- (void)disposeWithError:(FlutterError *_Nullable *_Nonnull)error {
  // In some hot restart scenarios, dispose can be called twice, so no-op after the first time.
  if (_disposed) {
    return;
  }
  _disposed = YES;

  if (_listenersRegistered) {
    [[NSNotificationCenter defaultCenter] removeObserver:self];
    FVPRemoveKeyValueObservers(self, FVPGetPlayerItemObservations(), self.player.currentItem);
    FVPRemoveKeyValueObservers(self, FVPGetPlayerObservations(), self.player);
  }

  if (_firstRoundObserver != nil) {
    [_player removeTimeObserver:_firstRoundObserver];
  }
  [self.player replaceCurrentItemWithPlayerItem:nil];

  if (_onDisposed) {
    _onDisposed();
  }
  [self.eventListener videoPlayerWasDisposed];
}

- (void)setEventListener:(NSObject<FVPVideoEventListener> *)eventListener {
  _eventListener = eventListener;
  // The first time an event listener is set, set up video event listeners to relay status changes
  // changes to the event listener.
  if (eventListener && !_listenersRegistered) {
    AVPlayerItem *item = self.player.currentItem;
    // If the item is already ready to play, ensure that the intialized event is sent first.
    [self reportStatusForPlayerItem:item];
    // Set up all necessary observers to report video events.
    [self registerListenersForPlayerItem:item];
    FVPRegisterKeyValueObservers(self, FVPGetPlayerObservations(), _player);
    _listenersRegistered = YES;
  }
}

- (void)registerListenersForPlayerItem:(AVPlayerItem *)item {
  FVPRegisterKeyValueObservers(self, FVPGetPlayerItemObservations(), item);
  [[NSNotificationCenter defaultCenter] addObserver:self
                                           selector:@selector(itemDidPlayToEndTime:)
                                               name:AVPlayerItemDidPlayToEndTimeNotification
                                             object:item];
  // The access log carries the playing variant's bitrate, often only after presentationSize was
  // first reported; report again when it gets an entry.
  [[NSNotificationCenter defaultCenter] addObserver:self
                                           selector:@selector(itemDidAddAccessLogEntry:)
                                               name:AVPlayerItemNewAccessLogEntryNotification
                                             object:item];
  [[NSNotificationCenter defaultCenter] addObserver:self
                                           selector:@selector(itemDidStall:)
                                               name:AVPlayerItemPlaybackStalledNotification
                                             object:item];
}

/// An AirPlay receiver loads the video itself and can't reach the cache server on 127.0.0.1, so a
/// cached video goes on from its internet address, at the same place.
/// shortcut: without the video's HTTP headers, keep them here once an app sets any.
- (void)continueFromInternetDuringExternalPlayback {
  AVPlayerItem *cachedItem = _player.currentItem;
  if (_disposed || !_player.externalPlaybackActive ||
      ![cachedItem.asset isKindOfClass:[AVURLAsset class]]) {
    return;
  }
  NSURL *cachedURL = ((AVURLAsset *)cachedItem.asset).URL;
  NSURL *internetURL =
      _lowStart.videoURL ?: [FVPVideoPlayerCacheManager internetURLForResolvedURL:cachedURL];
  if ([internetURL isEqual:cachedURL]) {
    return;
  }

  [[NSNotificationCenter defaultCenter] removeObserver:self];
  FVPRemoveKeyValueObservers(self, FVPGetPlayerItemObservations(), cachedItem);
  AVPlayerItem *item = [AVPlayerItem playerItemWithURL:internetURL];
  item.videoComposition = cachedItem.videoComposition;
  // An output belongs to one item. The picture comes back to this device when AirPlay ends.
  AVPlayerItemVideoOutput *videoOutput = _pixelBufferSource.videoOutput;
  [cachedItem removeOutput:videoOutput];
  [item addOutput:videoOutput];
  [item seekToTime:self.positionInRound
        toleranceBefore:kCMTimeZero
         toleranceAfter:kCMTimeZero
      completionHandler:nil];
  _lowStart = nil;
  [_player replaceCurrentItemWithPlayerItem:item];
  [self registerListenersForPlayerItem:item];
  [self applyForwardBufferForCurrentRole];
}

- (void)itemDidAddAccessLogEntry:(NSNotification *)notification {
  // Posted on an arbitrary queue; events must be sent from the main thread.
  __weak typeof(self) weakSelf = self;
  AVPlayerItem *item = notification.object;
  dispatch_async(dispatch_get_main_queue(), ^{
    typeof(self) strongSelf = weakSelf;
    if (strongSelf == nil || strongSelf->_disposed || strongSelf.player.currentItem != item) {
      return;
    }
    [strongSelf reportPresentationSizeForPlayerItem:item];
  });
}

/// A stalled video goes on once its forward buffer is full again: with the 10 s of a playing video
/// that was a pause of 6-12 s on a slow connection. It asks for little until it goes on.
- (void)itemDidStall:(NSNotification *)notification {
  // Posted on an arbitrary queue.
  __weak typeof(self) weakSelf = self;
  AVPlayerItem *item = notification.object;
  dispatch_async(dispatch_get_main_queue(), ^{
    typeof(self) strongSelf = weakSelf;
    if (strongSelf == nil || strongSelf->_disposed || strongSelf.player.currentItem != item ||
        item.isPlaybackLikelyToKeepUp) {
      return;
    }
    strongSelf->_isStalled = YES;
    [strongSelf applyForwardBufferForCurrentRole];
  });
}

- (void)itemDidPlayToEndTime:(NSNotification *)notification {
  if (_isLooping) {
    AVPlayerItem *p = [notification object];
    if (_lowStart.videoDuration > 0) {
      // The first round is not shown again.
      [self seekToPositionInSecondRound:kCMTimeZero completionHandler:nil];
    } else {
      [p seekToTime:kCMTimeZero completionHandler:nil];
    }
  } else {
    [self.eventListener videoPlayerDidComplete];
  }
}

const int64_t TIME_UNSET = -9223372036854775807;

NS_INLINE int64_t FVPCMTimeToMillis(CMTime time) {
  // When CMTIME_IS_INDEFINITE return a value that matches TIME_UNSET from ExoPlayer2 on Android.
  // Fixes https://github.com/flutter/flutter/issues/48670
  if (CMTIME_IS_INDEFINITE(time)) return TIME_UNSET;
  if (time.timescale == 0) return 0;
  return time.value * 1000 / time.timescale;
}

NS_INLINE CGFloat radiansToDegrees(CGFloat radians) {
  // Input range [-pi, pi] or [-180, 180]
  CGFloat degrees = GLKMathRadiansToDegrees((float)radians);
  if (degrees < 0) {
    // Convert -90 to 270 and -180 to 180
    return degrees + 360;
  }
  // Output degrees in between [0, 360]
  return degrees;
};

- (AVMutableVideoComposition *)videoCompositionWithTransform:(CGAffineTransform)transform
                                                       asset:(NSObject<FVPAVAsset> *)asset
                                                  videoTrack:(AVAssetTrack *)videoTrack {
  AVMutableVideoCompositionInstruction *instruction =
      [AVMutableVideoCompositionInstruction videoCompositionInstruction];
  instruction.timeRange = CMTimeRangeMake(kCMTimeZero, asset.duration);
  AVMutableVideoCompositionLayerInstruction *layerInstruction =
      [AVMutableVideoCompositionLayerInstruction
          videoCompositionLayerInstructionWithAssetTrack:videoTrack];
  [layerInstruction setTransform:_preferredTransform atTime:kCMTimeZero];

  AVMutableVideoComposition *videoComposition = [AVMutableVideoComposition videoComposition];
  instruction.layerInstructions = @[ layerInstruction ];
  videoComposition.instructions = @[ instruction ];

  // If in portrait mode, switch the width and height of the video
  CGFloat width = videoTrack.naturalSize.width;
  CGFloat height = videoTrack.naturalSize.height;
  NSInteger rotationDegrees =
      (NSInteger)round(radiansToDegrees(atan2(_preferredTransform.b, _preferredTransform.a)));
  if (rotationDegrees == 90 || rotationDegrees == 270) {
    width = videoTrack.naturalSize.height;
    height = videoTrack.naturalSize.width;
  }
  videoComposition.renderSize = CGSizeMake(width, height);

  videoComposition.sourceTrackIDForFrameTiming = videoTrack.trackID;
  if (FVPFrameDurationIsValid(videoTrack.minFrameDuration)) {
    videoComposition.frameDuration = videoTrack.minFrameDuration;
  } else {
    NSLog(@"Warning: videoTrack.minFrameDuration for input video is invalid, please report this to "
          @"https://github.com/flutter/flutter/issues with input video attached.");
    videoComposition.frameDuration = CMTimeMake(1, 30);
  }

  return videoComposition;
}

- (void)observeValueForKeyPath:(NSString *)path
                      ofObject:(id)object
                        change:(NSDictionary *)change
                       context:(void *)context {
  if (context == timeRangeContext) {
    // A paused video that goes on loading, when the connection has become slow.
    [self limitLoadingWhilePaused];
    NSMutableArray<NSArray<NSNumber *> *> *values = [[NSMutableArray alloc] init];
    for (NSValue *rangeValue in [object loadedTimeRanges]) {
      CMTimeRange range = [rangeValue CMTimeRangeValue];
      if (_lowStart != nil) {
        range = [self rangeInRound:range];
        if (CMTIMERANGE_IS_EMPTY(range)) {
          continue;
        }
      }
      [values addObject:@[
        @(FVPCMTimeToMillis(range.start)),
        @(FVPCMTimeToMillis(range.duration)),
      ]];
    }
    [self.eventListener videoPlayerDidUpdateBufferRegions:values];
  } else if (context == statusContext) {
    AVPlayerItem *item = (AVPlayerItem *)object;
    [self reportStatusForPlayerItem:item];
  } else if (context == playbackLikelyToKeepUpContext) {
    [self updatePlayingState];
    if ([[_player currentItem] isPlaybackLikelyToKeepUp]) {
      if (_isStalled) {
        _isStalled = NO;
        [self rampForwardBufferAfterStart];
        [self applyForwardBufferForCurrentRole];
      }
      [self.eventListener videoPlayerDidEndBuffering];
    } else {
      [self.eventListener videoPlayerDidStartBuffering];
    }
  } else if (context == rateContext) {
    // Important: Make sure to cast the object to AVPlayer when observing the rate property,
    // as it is not available in AVPlayerItem.
    AVPlayer *player = (AVPlayer *)object;
    [self.eventListener videoPlayerDidSetPlaying:(player.rate > 0)];
  } else if (context == presentationSizeContext) {
    [self reportPresentationSizeForPlayerItem:(AVPlayerItem *)object];
  } else if (context == externalPlaybackActiveContext) {
    // Not from within the player's own notification, as this replaces its item.
    __weak typeof(self) weakSelf = self;
    dispatch_async(dispatch_get_main_queue(), ^{
      [weakSelf continueFromInternetDuringExternalPlayback];
      [weakSelf limitLoadingWhilePaused];
    });
  }
}

/// Reports the item's presentation size (and the indicated bitrate of the variant, when the access
/// log has one) so Dart can tell which HLS variant is on screen.
- (void)reportPresentationSizeForPlayerItem:(AVPlayerItem *)item {
  CGSize size = item.presentationSize;
  if (size.width <= 0 || size.height <= 0 ||
      ![self.eventListener respondsToSelector:@selector(videoPlayerDidChangeVideoSize:bitrate:)]) {
    return;
  }
  // accessLog is a synchronous round trip to the media server. Sizes arrive while a feed swipe sets
  // up the next players, when that server is busiest: on the main thread the read took 20-90 ms
  // per call and stalled the swipe animation. Read it on a serial queue, which keeps the reports in
  // order, and report from the main thread.
  __weak typeof(self) weakSelf = self;
  dispatch_async(FVPAccessLogQueue(), ^{
    double indicatedBitrate = item.accessLog.events.lastObject.indicatedBitrate;
    dispatch_async(dispatch_get_main_queue(), ^{
      typeof(self) strongSelf = weakSelf;
      if (strongSelf == nil || strongSelf->_disposed || strongSelf.player.currentItem != item) {
        return;
      }
      int64_t bitrate = indicatedBitrate > 0 ? (int64_t)indicatedBitrate : 0;
      [strongSelf.eventListener videoPlayerDidChangeVideoSize:size bitrate:bitrate];
    });
  });
}

- (void)reportStatusForPlayerItem:(AVPlayerItem *)item {
  NSAssert(self.eventListener,
           @"reportStatusForPlayerItem was called when the event listener was not set.");
  switch (item.status) {
    case AVPlayerItemStatusFailed:
      [self sendFailedToLoadVideoEvent];
      break;
    case AVPlayerItemStatusUnknown:
      break;
    case AVPlayerItemStatusReadyToPlay:
      if (!_isInitialized) {
        AVPlayerItemVideoOutput *videoOutput = self.pixelBufferSource.videoOutput;
        if (videoOutput && ![item.outputs containsObject:videoOutput]) {
          [item addOutput:videoOutput];
        }
        [self reportInitialized];
        [self updatePlayingState];
      }
      break;
  }
}

- (void)updatePlayingState {
  if (!_isInitialized) {
    return;
  }
  if (_isPlaying) {
    // Calling play is the same as setting the rate to 1.0 (or to defaultRate depending on iOS
    // version) so last set playback speed must be set here if any instead.
    // https://github.com/flutter/flutter/issues/71264
    // https://github.com/flutter/flutter/issues/73643
    if (_targetPlaybackSpeed) {
      [self updateRate];
    } else if (![self startLoadedVideoAtRate:1.0]) {
      [_player play];
    }
  } else {
    [_player pause];
  }
}

/// Synchronizes the player's playback rate with targetPlaybackSpeed, constrained by the playback
/// rate capabilities of the player's current item.
- (void)updateRate {
  // See https://developer.apple.com/library/archive/qa/qa1772/_index.html for an explanation of
  // these checks.
  // If status is not AVPlayerItemStatusReadyToPlay then both canPlayFastForward
  // and canPlaySlowForward are always false and it is unknown whether video can
  // be played at these speeds, updatePlayingState will be called again when
  // status changes to AVPlayerItemStatusReadyToPlay.
  float speed = _targetPlaybackSpeed.floatValue;
  BOOL readyToPlay = _player.currentItem.status == AVPlayerItemStatusReadyToPlay;
  if (speed > 2.0 && !_player.currentItem.canPlayFastForward) {
    if (!readyToPlay) {
      return;
    }
    speed = 2.0;
  }
  if (speed < 1.0 && !_player.currentItem.canPlaySlowForward) {
    if (!readyToPlay) {
      return;
    }
    speed = 1.0;
  }
  if (![self startLoadedVideoAtRate:speed]) {
    _player.rate = speed;
  }
}

/// A start left to AVPlayer stands still for 0.2 s, even with the whole video loaded: it weighs its
/// buffer first and then waits for the sound. One set for a moment moves in half that time, with
/// picture and sound together.
///
/// Returns NO if the video has to start the ordinary way.
- (BOOL)startLoadedVideoAtRate:(float)rate {
  if (_player.timeControlStatus == AVPlayerTimeControlStatusPlaying) {
    // Dart sends the speed again after each play, which must not start the video anew.
    return _player.rate == rate;
  }
  AVPlayerItem *item = _player.currentItem;
  if (!_hasBufferConfiguration || !_player.automaticallyWaitsToMinimizeStalling || _seekCount > 0 ||
      item.status != AVPlayerItemStatusReadyToPlay || _player.externalPlaybackActive) {
    return NO;
  }
  // AVPlayer renews the loaded ranges only twice a second. A video that just became ready often has
  // none yet, with its first second there. Its sound would miss the start by 40-60 ms, so only a
  // muted one starts then.
  BOOL isMutedAndLoaded = _player.volume == 0 && item.playbackLikelyToKeepUp;
  if (!isMutedAndLoaded && [self secondsLoadedAhead] < 1) {
    return NO;
  }
#if TARGET_OS_IOS
  if (FVPOutputLatency > FVPStartLeadTime) {
    // The sound would be heard too late for that start, and lose its first moment.
    return NO;
  }
#endif
  // AVPlayer refuses a start time while it may wait for its buffer. It waits again right after, for
  // when the video runs out of data.
  _player.automaticallyWaitsToMinimizeStalling = NO;
  CMTime startTime = CMTimeAdd(CMClockGetTime(CMClockGetHostTimeClock()),
                               CMTimeMakeWithSeconds(FVPStartLeadTime, NSEC_PER_SEC));
  [_player setRate:rate time:kCMTimeInvalid atHostTime:startTime];
  _player.automaticallyWaitsToMinimizeStalling = YES;
  return YES;
}

- (NSTimeInterval)secondsLoadedAhead {
  AVPlayerItem *item = _player.currentItem;
  NSTimeInterval now = CMTimeGetSeconds(item.currentTime);
  NSTimeInterval ahead = 0;
  for (NSValue *rangeValue in item.loadedTimeRanges) {
    CMTimeRange range = rangeValue.CMTimeRangeValue;
    // The first picture of a video can lie a little after its start.
    if (CMTimeGetSeconds(range.start) <= now + 0.1) {
      ahead = MAX(ahead, CMTimeGetSeconds(CMTimeRangeGetEnd(range)) - now);
    }
  }
  return ahead;
}

- (void)sendFailedToLoadVideoEvent {
  // Prefer more detailed error information from tracks loading.
  NSError *error;
  if ([self.player.currentItem.asset statusOfValueForKey:@"tracks"
                                                   error:&error] != AVKeyValueStatusFailed) {
    error = self.player.currentItem.error;
  }
  __block NSMutableOrderedSet<NSString *> *details =
      [NSMutableOrderedSet orderedSetWithObject:@"Failed to load video"];
  void (^add)(NSString *) = ^(NSString *detail) {
    if (detail != nil) {
      [details addObject:detail];
    }
  };
  NSError *underlyingError = error.userInfo[NSUnderlyingErrorKey];
  add(error.localizedDescription);
  add(error.localizedFailureReason);
  add(underlyingError.localizedDescription);
  add(underlyingError.localizedFailureReason);
  NSString *message = [details.array componentsJoinedByString:@": "];
  [self.eventListener videoPlayerDidErrorWithMessage:message];
}

- (void)reportInitialized {
  AVPlayerItem *currentItem = self.player.currentItem;
  NSAssert(currentItem.status == AVPlayerItemStatusReadyToPlay,
           @"reportInitializedIfReadyToPlay was called when the item wasn't ready to play.");
  NSAssert(!_isInitialized, @"reportInitializedIfReadyToPlay should only be called once.");

  _isInitialized = YES;
  [self applyForwardBufferForCurrentRole];
  [self observeEndOfFirstRound];
  [self.eventListener videoPlayerDidInitializeWithDuration:self.duration
                                                      size:currentItem.presentationSize];
}

#pragma mark - Low start

/// The length of the video if it started low, so that the item holds it twice. Else 0.
- (CMTime)lowStartDuration {
  // As exact as the lengths in a playlist.
  return CMTimeMakeWithSeconds(_lowStart.videoDuration, USEC_PER_SEC);
}

/// Where the round that plays starts in the item.
- (CMTime)roundStart {
  if (_lowStart.videoDuration == 0) {
    return kCMTimeZero;
  }
  // Nil, and so in the first round, until the item is ready.
  NSTimeInterval date = _player.currentItem.currentDate.timeIntervalSinceReferenceDate;
  return date > FVPSecondRoundDate / 2
             ? CMTimeSubtract(_player.currentTime,
                              CMTimeMakeWithSeconds(date - FVPSecondRoundDate, USEC_PER_SEC))
             : kCMTimeZero;
}

- (CMTime)positionInRound {
  if (_lowStart.videoDuration == 0) {
    return _player.currentTime;
  }
  // The first round can go on past the video's end, with what is left of its sound.
  return CMTimeMinimum(CMTimeSubtract(_player.currentTime, self.roundStart), self.lowStartDuration);
}

/// The part of `range`, of the item, that lies in the round that plays, seen from its start.
- (CMTimeRange)rangeInRound:(CMTimeRange)range {
  if (_lowStart.videoDuration == 0) {
    return range;
  }
  CMTime roundStart = self.roundStart;
  range = CMTimeRangeGetIntersection(range, CMTimeRangeMake(roundStart, self.lowStartDuration));
  return CMTimeRangeMake(CMTimeSubtract(range.start, roundStart), range.duration);
}

/// Whether a viewer who is at the current time finds `position` of the video in the second round
/// only. A video that is past its low part and goes back there would be soft again. Except back to
/// its start while it is paused, as a feed does with one swiped away: it starts anew.
- (BOOL)isInSecondRoundOnly:(CMTime)position {
  NSTimeInterval lowDuration = _lowStart.lowDuration;
  return CMTimeGetSeconds(position) < lowDuration &&
         CMTimeGetSeconds(_player.currentTime) >= lowDuration &&
         CMTimeCompare(self.roundStart, kCMTimeZero) == 0 &&
         (_isPlaying || CMTimeCompare(position, kCMTimeZero) > 0);
}

- (void)seekToPositionInSecondRound:(CMTime)position
                  completionHandler:(void (^_Nullable)(BOOL))completionHandler {
  [_player.currentItem
             seekToDate:[NSDate dateWithTimeIntervalSinceReferenceDate:FVPSecondRoundDate +
                                                                       CMTimeGetSeconds(position)]
      completionHandler:completionHandler];
}

- (void)observeEndOfFirstRound {
  if (_lowStart.videoDuration == 0) {
    return;
  }
  __weak typeof(self) weakSelf = self;
  _firstRoundObserver =
      [_player addBoundaryTimeObserverForTimes:@[ [NSValue valueWithCMTime:self.lowStartDuration] ]
                                         queue:dispatch_get_main_queue()
                                    usingBlock:^{
                                      [weakSelf videoDidEndInFirstRound];
                                    }];
}

/// Repeats the video at its end, as every other. By itself the item would play what is left of the
/// sound first, under a picture that stands still.
- (void)videoDidEndInFirstRound {
  // A second round that is still to load is not loaded sooner by a seek.
  if (_isLooping && _lowStart != nil && CMTimeCompare(self.roundStart, kCMTimeZero) == 0 &&
      self.secondsLoadedAhead > 1) {
    [self seekToPositionInSecondRound:kCMTimeZero completionHandler:nil];
  }
}

#pragma mark - FVPVideoPlayerInstanceApi

- (void)playWithError:(FlutterError *_Nullable *_Nonnull)error {
  if (!_isPlaying) {
    [self rampForwardBufferAfterStart];
  }
  _isPlaying = YES;
  [self applyForwardBufferForCurrentRole];
  [self updatePlayingState];
}

- (void)pauseWithError:(FlutterError *_Nullable *_Nonnull)error {
  _isPlaying = NO;
  [self applyForwardBufferForCurrentRole];
  [self updatePlayingState];
}

#pragma mark - Buffering

- (void)configureBufferingWithPreloadForwardBufferDuration:(NSTimeInterval)preloadForwardBufferDuration
                      automaticallyWaitsToMinimizeStalling:(BOOL)automaticallyWaitsToMinimizeStalling {
  _hasBufferConfiguration = YES;
  _preloadForwardBufferDuration = MAX(preloadForwardBufferDuration, 0);
  _player.automaticallyWaitsToMinimizeStalling = automaticallyWaitsToMinimizeStalling;
  [self applyForwardBufferForCurrentRole];
}

/// Seconds the playing video of a feed buffers ahead. Left to AVFoundation (0), it loads the whole
/// video on Wi-Fi, which a swipe then throws away.
static const NSTimeInterval FVPPlayingForwardBufferDuration = 10;

/// Until a video has played FVPStartRampDelay seconds it buffers only one 4 s segment ahead: most
/// videos swiped past go within seconds, and the next ones need the connection meanwhile.
static const NSTimeInterval FVPStartForwardBufferDuration = 4;
static const NSTimeInterval FVPStartRampDelay = 2;

/// A video counts as ready once this much is buffered, so until then it asks for the least that
/// AVFoundation accepts (below 1 it uses its own default). Asking for 3 s or more held a video back
/// until almost all of its first segment had arrived, about a second on a slow connection.
static const NSTimeInterval FVPLoadingForwardBufferDuration = 1;

/// A stalled video goes on with this much. One second stopped it almost twice as often on a
/// connection too slow for it, for the same time in all.
static const NSTimeInterval FVPStalledForwardBufferDuration = 2;

/// A feed keeps several players alive around the current video. Without a limit every paused,
/// preloaded player keeps downloading as much as AVFoundation decides, competing with the video
/// on screen for bandwidth. While paused, buffer only the preload duration.
- (void)applyForwardBufferForCurrentRole {
  if (!_hasBufferConfiguration) {
    return;
  }
  NSTimeInterval playingDuration =
      _hasPlayedPastStart ? FVPPlayingForwardBufferDuration : FVPStartForwardBufferDuration;
  NSTimeInterval duration = _isPlaying ? playingDuration : _preloadForwardBufferDuration;
  if (_isStalled) {
    duration = FVPStalledForwardBufferDuration;
  } else if (!_isInitialized) {
    duration = FVPLoadingForwardBufferDuration;
  }
  AVPlayerItem *item = _player.currentItem;
  if (item != nil && item.preferredForwardBufferDuration != duration) {
    item.preferredForwardBufferDuration = duration;
    os_log_debug(FVPVideoPipelineLog(), "fwdbuf sec=%.1f playing=%d", duration, _isPlaying);
  }
  [self limitLoadingWhilePaused];
}

/// On a connection slower than the video AVPlayer loads a paused one to its end, whatever its
/// forward buffer is. Only an end time stops it. Taking it away makes AVPlayer prepare the video
/// anew, which then starts 0.1 s later and loads more at once, so a fast connection does without.
///
/// A playing video would end there and a seek past it would never finish, so this has to be called
/// before either, and again after it.
- (void)limitLoadingWhilePaused {
  AVPlayerItem *item = _player.currentItem;
  // A video in one file goes back to its start when it gets an end time. A low start that does not
  // repeat has one of its own, see setLooping:.
  if (_cacheManager == nil || ![item.asset isKindOfClass:[AVURLAsset class]] ||
      ![((AVURLAsset *)item.asset).URL.pathExtension isEqualToString:@"m3u8"] ||
      (_lowStart.videoDuration > 0 && !_isLooping)) {
    return;
  }
  BOOL isLimited = CMTIME_IS_VALID(item.forwardPlaybackEndTime);
  if (!_isInitialized || _isPlaying || _seekCount > 0 || _player.externalPlaybackActive ||
      !_cacheManager.isConnectionSlow) {
    if (isLimited) {
      item.forwardPlaybackEndTime = kCMTimeInvalid;
    }
    return;
  }
  CMTime preloadDuration = CMTimeMakeWithSeconds(_preloadForwardBufferDuration, NSEC_PER_SEC);
  CMTime endTime = CMTimeAdd(item.currentTime, preloadDuration);
  // With an end time at its own end a video did not play on. There is little left to load there.
  if (!isLimited && CMTimeCompare(CMTimeAdd(endTime, preloadDuration), item.duration) <= 0) {
    item.forwardPlaybackEndTime = endTime;
  }
}

/// Starts a video on FVPStartForwardBufferDuration and raises it once the video has played
/// FVPStartRampDelay seconds without a pause.
- (void)rampForwardBufferAfterStart {
  _hasPlayedPastStart = NO;
  NSUInteger generation = ++_startGeneration;
  __weak typeof(self) weakSelf = self;
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(FVPStartRampDelay * NSEC_PER_SEC)),
                 dispatch_get_main_queue(), ^{
                   typeof(self) strongSelf = weakSelf;
                   if (strongSelf == nil || !strongSelf->_isPlaying ||
                       generation != strongSelf->_startGeneration) {
                     return;
                   }
                   AVPlayer *player = strongSelf->_player;
                   BOOL isWaiting = player.timeControlStatus ==
                                    AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate;
                   if (isWaiting && !player.currentItem.isPlaybackLikelyToKeepUp) {
                     // It still waits for its first data, and goes on with as little as a stalled
                     // one.
                     strongSelf->_isStalled = YES;
                     [strongSelf applyForwardBufferForCurrentRole];
                     return;
                   }
                   strongSelf->_hasPlayedPastStart = YES;
                   [strongSelf applyForwardBufferForCurrentRole];
                 });
}

- (nullable NSNumber *)position:(FlutterError *_Nullable *_Nonnull)error {
  return @(FVPCMTimeToMillis(self.positionInRound));
}

- (void)seekTo:(NSInteger)position completion:(void (^)(FlutterError *_Nullable))completion {
  // A paused player already at the position has nothing to seek. Feeds seek a
  // preloaded video to its start right before playing it; on iOS 17+ that
  // seek still goes through the player's command queue, and the play and
  // video output setup that follow wait behind it, which blocked the main
  // thread for 30-70 ms while the swiped-to page was settling.
  if (!_isPlaying && FVPCMTimeToMillis(self.positionInRound) == position) {
    if (completion) {
      dispatch_async(dispatch_get_main_queue(), ^{
        completion(nil);
      });
    }
    return;
  }
  CMTime targetCMTime = CMTimeMake(position, 1000);
  CMTimeValue duration = _player.currentItem.asset.duration.value;
  BOOL isInSecondRoundOnly = NO;
  if (_lowStart != nil) {
    isInSecondRoundOnly = [self isInSecondRoundOnly:targetCMTime];
    targetCMTime = CMTimeAdd(self.roundStart, targetCMTime);
    duration = self.duration;
  }
  // Without adding tolerance when seeking to duration,
  // seekToTime will never complete, and this call will hang.
  // see issue https://github.com/flutter/flutter/issues/124475.
  CMTime tolerance = position == duration ? CMTimeMake(1, 1000) : kCMTimeZero;
  void (^completionHandler)(BOOL) = ^(BOOL completed) {
    dispatch_async(dispatch_get_main_queue(), ^{
      self->_seekCount--;
      [self limitLoadingWhilePaused];
      if (completion) {
        completion(nil);
      }
    });
  };
  _seekCount++;
  [self limitLoadingWhilePaused];
  if (isInSecondRoundOnly) {
    [self seekToPositionInSecondRound:targetCMTime completionHandler:completionHandler];
    return;
  }
  [_player seekToTime:targetCMTime
        toleranceBefore:tolerance
         toleranceAfter:tolerance
      completionHandler:completionHandler];
}

- (void)setLooping:(BOOL)looping error:(FlutterError *_Nullable *_Nonnull)error {
  _isLooping = looping;
  if (_lowStart.videoDuration > 0) {
    // Such a video is said to repeat. One that does not after all ends with the round that plays.
    _player.currentItem.forwardPlaybackEndTime =
        looping ? kCMTimeInvalid : CMTimeAdd(self.roundStart, self.lowStartDuration);
  }
}

- (void)setVolume:(double)volume error:(FlutterError *_Nullable *_Nonnull)error {
  _player.volume = (float)((volume < 0.0) ? 0.0 : ((volume > 1.0) ? 1.0 : volume));
}

- (void)setPlaybackSpeed:(double)speed error:(FlutterError *_Nullable *_Nonnull)error {
  _targetPlaybackSpeed = @(speed);
  [self updatePlayingState];
}

- (void)getVideoTracks:(void (^)(FVPNativeVideoTrackData *_Nullable,
                                 FlutterError *_Nullable))completion {
  NSMutableArray<FVPMediaSelectionVideoTrackData *> *mediaSelectionTracks = [NSMutableArray array];

  AVPlayerItem *currentItem = _player.currentItem;
  if (!currentItem) {
    completion(nil, nil);
    return;
  }

  AVURLAsset *urlAsset = (AVURLAsset *)currentItem.asset;
  if (![urlAsset isKindOfClass:[AVURLAsset class]]) {
    completion(nil, nil);
    return;
  }

  // Use AVAssetVariant API for iOS 15+ to get HLS variants
  if (@available(iOS 15.0, macOS 12.0, *)) {
    [urlAsset
        loadValuesAsynchronouslyForKeys:@[ kFVPAssetVariantsKey ]
                      completionHandler:^{
                        dispatch_async(dispatch_get_main_queue(), ^{
                          NSError *error = nil;
                          AVKeyValueStatus status =
                              [urlAsset statusOfValueForKey:kFVPAssetVariantsKey error:&error];

                          if (status == AVKeyValueStatusLoaded) {
                            NSArray<AVAssetVariant *> *variants = urlAsset.variants;
                            double currentBitrate = MAX(currentItem.preferredPeakBitRate, 0);

                            NSInteger variantIndex = 0;
                            for (AVAssetVariant *variant in variants) {
                              double peakBitRate = variant.peakBitRate;
                              CGSize videoSize = CGSizeZero;
                              double frameRate = 0;
                              NSString *codec = nil;

                              // Get video attributes if available
                              AVAssetVariantVideoAttributes *videoAttrs = variant.videoAttributes;
                              if (videoAttrs) {
                                videoSize = videoAttrs.presentationSize;
                                frameRate = videoAttrs.nominalFrameRate;
                                // Get codec from media sub types
                                NSArray *codecTypes = videoAttrs.codecTypes;
                                if (codecTypes.count > 0) {
                                  FourCharCode codecType = [codecTypes[0] unsignedIntValue];
                                  codec = [self codecStringFromFourCharCode:codecType];
                                }
                              }

                              // Determine if this variant is currently selected by comparing
                              // bitrates. Since AVPlayer doesn't expose the exact selected variant,
                              // we use a 10% tolerance to account for minor bitrate variations in
                              // adaptive streaming.
                              BOOL isSelected =
                                  (currentBitrate > 0 &&
                                   fabs(peakBitRate - currentBitrate) < peakBitRate * 0.1);

                              // Generate a human-readable resolution label (e.g., "1080p")
                              NSString *resolutionLabel = nil;
                              if (videoSize.height > 0) {
                                resolutionLabel =
                                    [NSString stringWithFormat:@"%.0fp", videoSize.height];
                              }

                              FVPMediaSelectionVideoTrackData *trackData =
                                  [self createVideoTrackDataWithIndex:variantIndex
                                                                label:resolutionLabel
                                                          peakBitRate:peakBitRate
                                                            videoSize:videoSize
                                                            frameRate:frameRate
                                                                codec:codec
                                                           isSelected:isSelected];
                              [mediaSelectionTracks addObject:trackData];
                              variantIndex++;
                            }
                          }

                          FVPNativeVideoTrackData *result =
                              [FVPNativeVideoTrackData makeWithAssetTracks:nil
                                                      mediaSelectionTracks:mediaSelectionTracks];
                          completion(result, nil);
                        });
                      }];
  } else {
    // For iOS < 15, AVAssetVariant API is not available. Return nil (not an error)
    // since the absence of variant data is expected on older OS versions.
    completion(nil, nil);
  }
}

/// Creates a video track data object with the given parameters, converting values to NSNumber
/// where appropriate and returning nil for invalid/zero values.
- (FVPMediaSelectionVideoTrackData *)createVideoTrackDataWithIndex:(NSInteger)index
                                                             label:(NSString *)label
                                                       peakBitRate:(double)peakBitRate
                                                         videoSize:(CGSize)videoSize
                                                         frameRate:(double)frameRate
                                                             codec:(NSString *)codec
                                                        isSelected:(BOOL)isSelected {
  return [FVPMediaSelectionVideoTrackData
      makeWithVariantIndex:index
                     label:label
                   bitrate:peakBitRate > 0 ? @((NSInteger)peakBitRate) : nil
                     width:videoSize.width > 0 ? @((NSInteger)videoSize.width) : nil
                    height:videoSize.height > 0 ? @((NSInteger)videoSize.height) : nil
                 frameRate:frameRate > 0 ? @(frameRate) : nil
                     codec:codec
                isSelected:isSelected];
}

/// Converts a FourCharCode codec type to a human-readable string for display in the UI.
/// These codec names help users understand the video encoding format of each quality variant.
- (NSString *)codecStringFromFourCharCode:(FourCharCode)code {
  switch (code) {
    case kCMVideoCodecType_H264:
      return @"avc1";
    case kCMVideoCodecType_HEVC:
      return @"hevc";
    case kCMVideoCodecType_VP9:
      return @"vp9";
    default:
      return nil;
  }
}

- (void)selectVideoTrackWithBitrate:(NSInteger)bitrate
                              error:(FlutterError *_Nullable *_Nonnull)error {
  AVPlayerItem *currentItem = _player.currentItem;
  if (!currentItem) {
    return;
  }

  // Set preferredPeakBitRate to select the quality
  // 0 means auto quality (adaptive streaming)
  currentItem.preferredPeakBitRate = (double)bitrate;
}

- (nullable NSArray<FVPMediaSelectionAudioTrackData *> *)getAudioTracks:
    (FlutterError *_Nullable *_Nonnull)error {
  AVPlayerItem *currentItem = _player.currentItem;
  NSAssert(currentItem, @"currentItem should not be nil");
  AVAsset *asset = currentItem.asset;

  // Get tracks from media selection (for HLS streams)
  AVMediaSelectionGroup *audioGroup =
      [asset mediaSelectionGroupForMediaCharacteristic:AVMediaCharacteristicAudible];

  NSMutableArray<FVPMediaSelectionAudioTrackData *> *mediaSelectionTracks =
      [[NSMutableArray alloc] init];

  if (audioGroup.options.count > 0) {
    AVMediaSelection *mediaSelection = currentItem.currentMediaSelection;
    AVMediaSelectionOption *currentSelection =
        [mediaSelection selectedMediaOptionInMediaSelectionGroup:audioGroup];

    for (NSInteger i = 0; i < audioGroup.options.count; i++) {
      AVMediaSelectionOption *option = audioGroup.options[i];
      NSString *displayName = option.displayName;

      NSString *languageCode = nil;
      if (option.locale) {
        languageCode = option.locale.languageCode;
      }

      NSArray<AVMetadataItem *> *titleItems =
          [AVMetadataItem metadataItemsFromArray:option.commonMetadata
                                         withKey:AVMetadataCommonKeyTitle
                                        keySpace:AVMetadataKeySpaceCommon];
      NSString *commonMetadataTitle = titleItems.firstObject.stringValue;

      BOOL isSelected = [currentSelection isEqual:option];

      FVPMediaSelectionAudioTrackData *trackData =
          [FVPMediaSelectionAudioTrackData makeWithIndex:i
                                             displayName:displayName
                                            languageCode:languageCode
                                              isSelected:isSelected
                                     commonMetadataTitle:commonMetadataTitle];

      [mediaSelectionTracks addObject:trackData];
    }
  }

  return mediaSelectionTracks;
}

- (void)selectAudioTrackAtIndex:(NSInteger)trackIndex
                          error:(FlutterError *_Nullable __autoreleasing *_Nonnull)error {
  AVPlayerItem *currentItem = _player.currentItem;
  NSAssert(currentItem, @"currentItem should not be nil");
  AVAsset *asset = currentItem.asset;

  AVMediaSelectionGroup *audioGroup =
      [asset mediaSelectionGroupForMediaCharacteristic:AVMediaCharacteristicAudible];

  if (audioGroup && trackIndex >= 0 && trackIndex < (NSInteger)audioGroup.options.count) {
    AVMediaSelectionOption *option = audioGroup.options[trackIndex];
    [currentItem selectMediaOption:option inMediaSelectionGroup:audioGroup];
  }
}

- (void)setPreventsDisplaySleepDuringVideoPlayback:(BOOL)preventsDisplaySleepDuringVideoPlayback
                                             error:(FlutterError *_Nullable *_Nonnull)error {
  self.player.preventsDisplaySleepDuringVideoPlayback = preventsDisplaySleepDuringVideoPlayback;
}

#pragma mark - Private

- (int64_t)duration {
  // Note: https://openradar.appspot.com/radar?id=4968600712511488
  // `[AVPlayerItem duration]` can be `kCMTimeIndefinite`,
  // use `[[AVPlayerItem asset] duration]` instead.
  return FVPCMTimeToMillis(_lowStart.videoDuration > 0 ? self.lowStartDuration
                                                       : _player.currentItem.asset.duration);
}

@end
