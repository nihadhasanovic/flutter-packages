// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

@import AVFoundation;

NS_ASSUME_NONNULL_BEGIN

/// The date of the second round's start, seen from the reference date, on which the first one
/// starts. Where the item has it differs from the lengths in the playlist: the sound of a video can
/// end after its picture, and the media before the length that the playlist gives it.
extern NSTimeInterval const FVPSecondRoundDate;

/// A video that starts with the first segment of its lowest quality, on a connection on which the
/// first segment of its own quality takes seconds.
///
/// AVPlayer cannot change the quality of a playlist it has, and one with both qualities would start
/// low again at every repeat. So the player gets a playlist that holds the video twice: once with
/// the low first segment, then once whole in its own quality, where it repeats from then on.
/// FVPVideoPlayer keeps the second round to itself.
@interface FVPLowStart : NSObject <AVAssetResourceLoaderDelegate>

/// The video's address on the internet.
@property(nonatomic, readonly) NSURL *videoURL;

/// The address the asset is to be made with, whose playlist this object serves.
@property(nonatomic, readonly) NSURL *playlistURL;

/// The length of the low segment. 0 until the playlist is served, and for a video that turned out
/// to have nothing to gain and is served as ever.
@property(atomic, readonly) NSTimeInterval lowDuration;

/// The length of the video. 0 as `lowDuration`.
@property(atomic, readonly) NSTimeInterval videoDuration;

/// Loads the playlist with `loader`, which is called at once and answers with nil for a video that
/// is to be served as ever, from `resolvedURL`.
- (instancetype)initWithVideoURL:(NSURL *)videoURL
                     resolvedURL:(NSURL *)resolvedURL
                          loader:(void (^)(void (^completion)(NSString *_Nullable playlist)))loader
    NS_DESIGNATED_INITIALIZER;
- (instancetype)init NS_UNAVAILABLE;

/// The playlist that holds the video twice, from the media playlists of its lowest and its own
/// quality. Nil unless both are whole, plain videos of the same length and of several segments.
+ (nullable NSString *)playlistWithLowPlaylist:(NSString *)lowPlaylist
                                         atURL:(NSURL *)lowURL
                                      playlist:(NSString *)playlist
                                         atURL:(NSURL *)url;

/// The address of the only quality in the master playlist the cache server gives out, or nil.
+ (nullable NSURL *)qualityPlaylistURLInMasterPlaylist:(NSString *)masterPlaylist
                                                 atURL:(NSURL *)url;

/// The lines of a playlist without empty ones and the spaces around them.
+ (NSArray<NSString *> *)linesOfPlaylist:(nullable NSString *)playlist;

/// The addresses that a playlist names: of its qualities, or of its segments.
+ (NSArray<NSURL *> *)addressesInPlaylist:(NSString *)playlist atURL:(NSURL *)url;

@end

NS_ASSUME_NONNULL_END
