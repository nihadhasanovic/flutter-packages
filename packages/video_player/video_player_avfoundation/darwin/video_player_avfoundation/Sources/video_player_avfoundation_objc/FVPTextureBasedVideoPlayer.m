// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#import "./include/video_player_avfoundation_objc/FVPTextureBasedVideoPlayer.h"
#import "./include/video_player_avfoundation_objc/FVPTextureBasedVideoPlayer_Test.h"

@interface FVPTextureBasedVideoPlayer ()
// The updater that drives callbacks to the engine to indicate that a new frame is ready.
@property(nonatomic) FVPFrameUpdater *frameUpdater;
// The display link that drives frameUpdater.
@property(nonatomic) NSObject<FVPDisplayLink> *displayLink;
// The latest buffer obtained from video output. This is stored so that it can be returned from
// copyPixelBuffer again if nothing new is available, since the engine has undefined behavior when
// returning NULL.
@property(nonatomic) CVPixelBufferRef latestPixelBuffer;
// The time that represents when the next frame displays. Set by draws, read on the main thread too.
@property(atomic) CFTimeInterval targetTime;
// When a draw was asked for that hasn't come yet, or 0.
@property(atomic) CFTimeInterval lastDrawRequest;
// Whether a new frame needs to be provided to the engine regardless of the current play/pause state
// (e.g., after a seek while paused). If YES, the display link should continue to run until the next
// frame is there and a draw was asked for.
@property(nonatomic, assign) BOOL waitingForFrame;

/// Ensures that the frame updater runs until a new frame is there, regardless of play/pause state.
- (void)expectFrame;
@end

@implementation FVPTextureBasedVideoPlayer

- (instancetype)initWithPlayerItem:(NSObject<FVPAVPlayerItem> *)item
                      frameUpdater:(FVPFrameUpdater *)frameUpdater
                       displayLink:(NSObject<FVPDisplayLink> *)displayLink
                         avFactory:(id<FVPAVFactory>)avFactory
                      viewProvider:(NSObject<FVPViewProvider> *)viewProvider {
  self = [super initWithPlayerItem:item avFactory:avFactory viewProvider:viewProvider];

  if (self) {
    _frameUpdater = frameUpdater;
    _displayLink = displayLink;
    _frameUpdater.displayLink = _displayLink;
    __weak typeof(self) weakSelf = self;
    _frameUpdater.needsDraw = ^BOOL {
      return [weakSelf shouldRequestDraw];
    };

    // This is to fix 2 bugs: 1. blank video for encrypted video streams on iOS 16
    // (https://github.com/flutter/flutter/issues/111457) and 2. swapped width and height for some
    // video streams (not just iOS 16).  (https://github.com/flutter/flutter/issues/109116). An
    // invisible AVPlayerLayer is used to overwrite the protection of pixel buffers in those streams
    // for issue #1, and restore the correct width and height for issue #2.
    _playerLayer = [AVPlayerLayer playerLayerWithPlayer:self.player];
#if TARGET_OS_IOS
    CALayer *flutterLayer = viewProvider.viewController.view.layer;
#else
    CALayer *flutterLayer = viewProvider.view.layer;
#endif
    [flutterLayer addSublayer:self.playerLayer];
  }
  return self;
}

- (void)dealloc {
  CVBufferRelease(_latestPixelBuffer);
}

- (void)setTextureIdentifier:(int64_t)textureIdentifier {
  self.frameUpdater.textureIdentifier = textureIdentifier;

  // Ensure that the first frame is drawn once available, even if the video isn't played, since
  // the engine is now expecting the texture to be populated.
  [self expectFrame];
}

- (void)expectFrame {
  self.waitingForFrame = YES;

  _displayLink.running = YES;
}

#pragma mark - Overrides

- (void)updatePlayingState {
  [super updatePlayingState];
  // If the texture is still waiting for an expected frame, the display link needs to keep
  // running until it arrives regardless of the play/pause state.
  _displayLink.running = self.isPlaying || self.waitingForFrame;
}

- (void)seekTo:(NSInteger)position completion:(void (^)(FlutterError *_Nullable))completion {
  CMTime previousCMTime = self.player.currentTime;
  [super seekTo:position
      completion:^(FlutterError *error) {
        if (CMTimeCompare(self.player.currentTime, previousCMTime) != 0) {
          // Ensure that a frame is drawn once available, even if currently paused. In theory a
          // race is possible here where the new frame has already drawn by the time this code
          // runs, and the display link stays on indefinitely, but that should be relatively
          // harmless. This must use the display link rather than just informing the engine that a
          // new frame is available because the seek completing doesn't guarantee that the pixel
          // buffer is already available.
          [self expectFrame];
        }

        if (completion) {
          completion(error);
        }
      }];
}

- (void)disposeWithError:(FlutterError *_Nullable *_Nonnull)error {
  [super disposeWithError:error];

  [self.playerLayer removeFromSuperlayer];

  _displayLink.running = NO;
  _displayLink = nil;
}

#pragma mark - FlutterTexture

/// The time for which a draw at `time` shows its frame, one refresh later.
///
/// Ensures video sampling at regular intervals. Draws don't come at exact intervals, so
/// CACurrentMediaTime returns irregular timestamps, which causes missed video frames. This time
/// goes on in whole refreshes from the last draw's instead, however many refreshes had no draw. The
/// range outside of which it starts anew should be narrow enough to make possible lag as small as
/// possible and at the same time wide enough to avoid too frequent resets, which would lead to
/// irregular sampling.
/// TODO: Ideally there would be a targetTimestamp of display link used by the flutter engine.
/// https://github.com/flutter/flutter/issues/159087
- (CFTimeInterval)targetTimeForDrawAtTime:(CFTimeInterval)time {
  const CFTimeInterval longestPause = 0.5;
  const double resetThreshold = 0.4;
  CFTimeInterval duration = self.frameUpdater.frameDuration;
  CFTimeInterval target = self.targetTime;
  if (duration > 0 && time - target <= longestPause) {
    target += round((time - target) / duration) * duration;
    if (fabs(target - time) <= duration * resetThreshold) {
      return target + duration;
    }
  }
  return time + duration;
}

- (BOOL)hasNewFrameForDrawAtTime:(CFTimeInterval)time {
  // A little later than the draw's own time, so that rounding doesn't put it before the frame.
  CFTimeInterval target = [self targetTimeForDrawAtTime:time] + 0.0005;
  return [self.pixelBufferSource
      hasNewPixelBufferForItemTime:[self.pixelBufferSource itemTimeForHostTime:target]];
}

/// Whether to ask the engine for a draw at this refresh: only for a new frame, a 30 fps video on a
/// 60 Hz screen needs every second one. Asked for once until the draw comes, and again after a while,
/// since a texture off screen isn't drawn.
- (BOOL)shouldRequestDraw {
  const CFTimeInterval repeatInterval = 0.25;
  // How long after the refresh its draw comes, about.
  const CFTimeInterval drawDelay = 0.002;
  CFTimeInterval currentTime = CACurrentMediaTime();
  if (currentTime - self.lastDrawRequest < repeatInterval ||
      ![self hasNewFrameForDrawAtTime:currentTime + self.frameUpdater.frameDuration + drawDelay]) {
    return NO;
  }
  self.lastDrawRequest = currentTime;
  if (!self.isPlaying) {
    // One request is enough for a picture that doesn't change: the engine keeps it in mind until it
    // draws the texture.
    _displayLink.running = NO;
  }
  return YES;
}

- (CVPixelBufferRef)copyPixelBuffer {
  self.lastDrawRequest = 0;
  CFTimeInterval currentTime = CACurrentMediaTime();
  CFTimeInterval duration = self.frameUpdater.frameDuration;
  self.targetTime = [self targetTimeForDrawAtTime:currentTime];

  CVPixelBufferRef buffer = NULL;
  CMTime outputItemTime = [self.pixelBufferSource itemTimeForHostTime:self.targetTime];
  if ([self.pixelBufferSource hasNewPixelBufferForItemTime:outputItemTime]) {
    buffer = [self.pixelBufferSource copyPixelBufferForItemTime:outputItemTime
                                             itemTimeForDisplay:NULL];
    if (buffer) {
      // Balance the owned reference from copyPixelBufferForItemTime.
      CVBufferRelease(self.latestPixelBuffer);
      self.latestPixelBuffer = buffer;
    }
  }

  if (self.waitingForFrame && buffer) {
    self.waitingForFrame = NO;
    // If the display link was only running temporarily to pick up a new frame while the video was
    // paused, stop it again.
    if (!self.isPlaying) {
      self.displayLink.running = NO;
    }
  }

  // Asking for the next draw only from displayLinkFired would miss frames: its call races with this
  // one and with the engine's own mark of an available frame.
  // https://github.com/flutter/flutter/issues/159162
  if (self.displayLink.running && [self hasNewFrameForDrawAtTime:currentTime + duration]) {
    self.lastDrawRequest = currentTime;
    dispatch_async(dispatch_get_main_queue(), ^{
      [self.frameUpdater.registry textureFrameAvailable:self.frameUpdater.textureIdentifier];
    });
  }

  // Add a retain for the engine, since the copyPixelBufferForItemTime has already been accounted
  // for, and the engine expects an owning reference.
  return CVBufferRetain(self.latestPixelBuffer);
}

- (void)onTextureUnregistered:(NSObject<FlutterTexture> *)texture {
  dispatch_async(dispatch_get_main_queue(), ^{
    if (!self.disposed) {
      FlutterError *error;
      [self disposeWithError:&error];
    }
  });
}

@end
