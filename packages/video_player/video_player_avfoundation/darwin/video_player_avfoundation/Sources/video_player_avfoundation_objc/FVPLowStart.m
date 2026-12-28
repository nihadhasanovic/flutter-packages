// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#import "./include/video_player_avfoundation_objc/FVPLowStart.h"

/// Makes AVPlayer ask this object for the playlist.
static NSString *const FVPLowStartScheme = @"lowstart";

/// The first segments of two qualities may differ by less than a frame.
static NSTimeInterval const FVPSegmentDurationTolerance = 0.02;

static NSString *const FVPSegmentTag = @"#EXTINF:";
static NSString *const FVPEndTag = @"#EXT-X-ENDLIST";
static NSString *const FVPDiscontinuityTag = @"#EXT-X-DISCONTINUITY";
/// The first round starts an hour after the reference date, which iOS 27 takes for no date at all,
/// the second one a day after it.
static NSString *const FVPFirstRoundTag = @"#EXT-X-PROGRAM-DATE-TIME:2001-01-01T01:00:00.000Z";
static NSString *const FVPSecondRoundTag = @"#EXT-X-PROGRAM-DATE-TIME:2001-01-02T00:00:00.000Z";
NSTimeInterval const FVPSecondRoundDate = 24 * 60 * 60;

@interface FVPLowStart ()
@property(atomic, readwrite) NSTimeInterval lowDuration;
@property(atomic, readwrite) NSTimeInterval videoDuration;
@end

@implementation FVPLowStart {
  NSURL *_resolvedURL;
  /// Left once the playlist is loaded. AVPlayer asks for it more than once.
  dispatch_group_t _loading;
  NSString *_playlist;
}

- (instancetype)initWithVideoURL:(NSURL *)videoURL
                     resolvedURL:(NSURL *)resolvedURL
                          loader:(void (^)(void (^)(NSString *_Nullable)))loader {
  self = [super init];
  if (self) {
    _videoURL = videoURL;
    _resolvedURL = resolvedURL;
    NSURLComponents *components = [NSURLComponents componentsWithURL:resolvedURL
                                             resolvingAgainstBaseURL:YES];
    components.scheme = FVPLowStartScheme;
    _playlistURL = components.URL;
    _loading = dispatch_group_create();
    dispatch_group_enter(_loading);
    loader(^(NSString *playlist) {
      self->_playlist = [playlist copy];
      // The first discontinuity ends the low part, the second one the first round.
      NSTimeInterval duration = 0;
      for (NSString *line in [FVPLowStart linesOfPlaylist:playlist]) {
        if ([line hasPrefix:FVPSegmentTag]) {
          duration += [line substringFromIndex:FVPSegmentTag.length].doubleValue;
        } else if ([line isEqualToString:FVPDiscontinuityTag] && self.lowDuration == 0) {
          self.lowDuration = duration;
        } else if ([line isEqualToString:FVPDiscontinuityTag]) {
          self.videoDuration = duration;
          break;
        }
      }
      dispatch_group_leave(self->_loading);
    });
  }
  return self;
}

- (BOOL)resourceLoader:(AVAssetResourceLoader *)resourceLoader
    shouldWaitForLoadingOfRequestedResource:(AVAssetResourceLoadingRequest *)request {
  dispatch_group_notify(_loading, dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
    if (request.isCancelled) {
      return;
    }
    if (self->_playlist == nil) {
      request.redirect = [NSURLRequest requestWithURL:self->_resolvedURL];
      request.response = [[NSHTTPURLResponse alloc] initWithURL:self.playlistURL
                                                     statusCode:302
                                                    HTTPVersion:nil
                                                   headerFields:nil];
      [request finishLoading];
      return;
    }
    NSData *data = [self->_playlist dataUsingEncoding:NSUTF8StringEncoding];
    request.contentInformationRequest.contentType = @"public.m3u-playlist";
    request.contentInformationRequest.contentLength = (long long)data.length;
    [request.dataRequest respondWithData:data];
    [request finishLoading];
  });
  return YES;
}

+ (nullable NSString *)playlistWithLowPlaylist:(NSString *)lowPlaylist
                                         atURL:(NSURL *)lowURL
                                      playlist:(NSString *)playlist
                                         atURL:(NSURL *)url {
  NSArray<NSString *> *lowLines = [self linesOfPlaylist:lowPlaylist];
  NSArray<NSString *> *lines = [self linesOfPlaylist:playlist];
  NSArray<NSNumber *> *lowDurations = [self durationsOfSegments:lowLines];
  NSArray<NSNumber *> *durations = [self durationsOfSegments:lines];
  if (durations.count < 2 || lowDurations.count != durations.count ||
      fabs(lowDurations[0].doubleValue - durations[0].doubleValue) > FVPSegmentDurationTolerance) {
    return nil;
  }
  // The segments, each a line for its length and one for its address, lie before the end tag.
  NSRange (^segments)(NSArray<NSString *> *, NSUInteger) =
      ^(NSArray<NSString *> *all, NSUInteger count) {
        return NSMakeRange(all.count - 1 - 2 * count, 2 * count);
      };
  NSRange wholeVideo = segments(lines, durations.count);
  NSRange lowVideo = segments(lowLines, durations.count);
  NSMutableArray<NSString *> *result =
      [[lines subarrayWithRange:NSMakeRange(0, wholeVideo.location)] mutableCopy];
  void (^add)(NSArray<NSString *> *, NSRange, NSURL *) =
      ^(NSArray<NSString *> *all, NSRange range, NSURL *base) {
        for (NSString *line in [all subarrayWithRange:range]) {
          NSString *address = [NSURL URLWithString:line relativeToURL:base].absoluteString ?: @"";
          [result addObject:[line hasPrefix:@"#"] ? line : address];
        }
      };
  [result addObject:FVPFirstRoundTag];
  add(lowLines, NSMakeRange(lowVideo.location, 2), lowURL);
  [result addObject:FVPDiscontinuityTag];
  add(lines, NSMakeRange(wholeVideo.location + 2, wholeVideo.length - 2), url);
  [result addObject:FVPDiscontinuityTag];
  [result addObject:FVPSecondRoundTag];
  add(lines, wholeVideo, url);
  [result addObject:FVPEndTag];
  if ([result containsObject:@""]) {
    return nil;
  }
  return [[result componentsJoinedByString:@"\n"] stringByAppendingString:@"\n"];
}

+ (nullable NSURL *)qualityPlaylistURLInMasterPlaylist:(NSString *)masterPlaylist
                                                 atURL:(NSURL *)url {
  NSURL *result = nil;
  BOOL isAddress = NO;
  for (NSString *line in [self linesOfPlaylist:masterPlaylist]) {
    if (isAddress) {
      if (result != nil) {
        return nil;
      }
      result = [NSURL URLWithString:line relativeToURL:url].absoluteURL;
    } else if ([line hasPrefix:@"#EXT-X-MEDIA:"]) {
      // Its sound or its subtitles are apart.
      return nil;
    }
    isAddress = [line hasPrefix:@"#EXT-X-STREAM-INF:"];
  }
  return result;
}

+ (NSArray<NSURL *> *)addressesInPlaylist:(NSString *)playlist atURL:(NSURL *)url {
  NSMutableArray<NSURL *> *addresses = [NSMutableArray array];
  for (NSString *line in [self linesOfPlaylist:playlist]) {
    NSURL *address = [line hasPrefix:@"#"] ? nil : [NSURL URLWithString:line relativeToURL:url];
    if (address != nil) {
      [addresses addObject:address.absoluteURL];
    }
  }
  return addresses;
}

+ (NSArray<NSString *> *)linesOfPlaylist:(nullable NSString *)playlist {
  NSMutableArray<NSString *> *lines = [NSMutableArray array];
  for (NSString *part in
       [playlist componentsSeparatedByCharactersInSet:NSCharacterSet.newlineCharacterSet]) {
    NSString *line = [part stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
    if (line.length > 0) {
      [lines addObject:line];
    }
  }
  return lines;
}

/// The lengths of the segments of a media playlist. Empty for one with anything in it that is not
/// known here, such as a key, or without its end: of that it cannot be told what it needs.
+ (NSArray<NSNumber *> *)durationsOfSegments:(NSArray<NSString *> *)lines {
  static NSArray<NSString *> *headerTags;
  static dispatch_once_t onceToken;
  dispatch_once(&onceToken, ^{
    headerTags = @[
      @"#EXTM3U", @"#EXT-X-VERSION:", @"#EXT-X-TARGETDURATION:", @"#EXT-X-MEDIA-SEQUENCE:",
      @"#EXT-X-PLAYLIST-TYPE:VOD", @"#EXT-X-INDEPENDENT-SEGMENTS"
    ];
  });
  NSMutableArray<NSNumber *> *durations = [NSMutableArray array];
  BOOL isAddress = NO;
  for (NSUInteger i = 0; i < lines.count; i++) {
    NSString *line = lines[i];
    if (isAddress) {
      if ([line hasPrefix:@"#"]) {
        return @[];
      }
      isAddress = NO;
    } else if ([line hasPrefix:FVPSegmentTag]) {
      NSTimeInterval duration = [line substringFromIndex:FVPSegmentTag.length].doubleValue;
      if (duration <= 0) {
        return @[];
      }
      [durations addObject:@(duration)];
      isAddress = YES;
    } else if ([line isEqualToString:FVPEndTag]) {
      return i == lines.count - 1 ? durations : @[];
    } else if (durations.count > 0 ||
               [headerTags indexOfObjectPassingTest:^BOOL(NSString *tag, NSUInteger _, BOOL *__) {
                 return [line hasPrefix:tag];
               }] == NSNotFound) {
      return @[];
    }
  }
  return @[];
}

@end
