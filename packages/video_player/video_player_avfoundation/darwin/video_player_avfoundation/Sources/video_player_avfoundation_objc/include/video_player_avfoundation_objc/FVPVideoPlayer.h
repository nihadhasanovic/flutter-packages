// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

@import AVFoundation;

#import "./VideoPlayerInstanceMessages.g.h"
#import "FVPAVFactory.h"
#import "FVPLowStart.h"
#import "FVPVideoEventListener.h"
#import "FVPVideoPlayerCacheManager.h"
#import "FVPViewProvider.h"

#if TARGET_OS_OSX
@import FlutterMacOS;
#else
@import Flutter;
#endif

NS_ASSUME_NONNULL_BEGIN

/// FVPVideoPlayer manages video playback using AVPlayer.
/// It provides methods for controlling playback, adjusting volume, and handling seeking.
/// This class contains all functionalities needed to manage video playback in platform views and is
/// typically used alongside NativeVideoViewFactory. If you need to display a video using a
/// texture, use FVPTextureBasedVideoPlayer instead.
@interface FVPVideoPlayer : NSObject <FVPVideoPlayerInstanceApi>
/// The AVPlayer instance used for video playback.
@property(nonatomic, readonly) AVPlayer *player;
/// Indicates whether the video player has been disposed.
@property(nonatomic, readonly) BOOL disposed;
/// Indicates whether the video player is set to loop.
@property(nonatomic) BOOL isLooping;
/// The current playback position of the video, in milliseconds.
@property(nonatomic, readonly) int64_t position;
/// The event listener to report video events to.
@property(nonatomic, nullable) NSObject<FVPVideoEventListener> *eventListener;
/// What serves the item's playlist, for a video that starts in its lowest quality. The playlist
/// holds the video twice; this class reports and seeks only within the round that plays.
@property(nonatomic, nullable) FVPLowStart *lowStart;
/// Knows how fast the connection is. Set for the videos that may start in their lowest quality:
/// while the connection is slow, such a video loads little while it is paused.
@property(nonatomic, nullable) FVPVideoPlayerCacheManager *cacheManager;
/// A block that will be called when dispose is called.
@property(nonatomic, nullable, copy) void (^onDisposed)(void);

/// Initializes a new instance of FVPVideoPlayer with the given AVPlayerItem, AV factory, and view
/// provider.
- (instancetype)initWithPlayerItem:(NSObject<FVPAVPlayerItem> *)item
                         avFactory:(id<FVPAVFactory>)avFactory
                      viewProvider:(NSObject<FVPViewProvider> *)viewProvider;

/// Applies the buffer options sent from Dart. While the player is paused (for example a
/// preloaded video next to the one on screen) the item buffers at most
/// `preloadForwardBufferDuration` seconds ahead; while playing, AVFoundation chooses.
- (void)configureBufferingWithPreloadForwardBufferDuration:(NSTimeInterval)preloadForwardBufferDuration
                      automaticallyWaitsToMinimizeStalling:(BOOL)automaticallyWaitsToMinimizeStalling
    NS_SWIFT_NAME(configureBuffering(preloadForwardBufferDuration:automaticallyWaitsToMinimizeStalling:));

@end

NS_ASSUME_NONNULL_END
