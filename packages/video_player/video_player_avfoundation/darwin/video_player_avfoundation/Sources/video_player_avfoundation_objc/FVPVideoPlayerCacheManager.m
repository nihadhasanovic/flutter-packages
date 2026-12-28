//
//  FVPVideoPlayerCacheManager.m
//  video_player_avfoundation
//
//  Created by Imran Spahić on 27. 2. 2024..
//

#import "./include/video_player_avfoundation_objc/FVPVideoPlayerCacheManager.h"
#import "./include/video_player_avfoundation_objc/FVPLowStart.h"
#import "./include/video_player_avfoundation_objc/FVPVideoPlayerOptions.h"
#import "./include/video_player_avfoundation_objc/FVPPlaybackMetrics.h"

@import Network;
@import QuartzCore;
#import <objc/message.h>
#import <objc/runtime.h>
#import <os/lock.h>
#import <stdatomic.h>
#if TARGET_OS_IOS
#import <UIKit/UIKit.h>
#endif

#import <SJMediaCacheServer/MCSAssetContent.h>
#import <SJMediaCacheServer/MCSAssetManager.h>
#import <SJMediaCacheServer/MCSCacheManager.h>
#import <SJMediaCacheServer/MCSDownload.h>
#import <SJMediaCacheServer/MCSRootDirectory.h>
#import <SJMediaCacheServer/MCSURL.h>
#import <SJMediaCacheServer/MCTcpSocketServer.h>
#import <SJMediaCacheServer/SJMediaCacheServer.h>

os_log_t FVPVideoPipelineLog(void) {
  static os_log_t log;
  static dispatch_once_t onceToken;
  dispatch_once(&onceToken, ^{
    log = os_log_create("video_player", "VPM");
  });
  return log;
}

// SJMediaCacheServer proxies remote HTTP(S) media (including HLS) through a local server so
// segments are cached to disk; it isn't meant to intercept local file URLs (e.g. bundled
// assets), so those are left untouched.
static BOOL FVPURLIsCacheableRemoteResource(NSURL *url) {
  NSString *scheme = url.scheme.lowercaseString;
  return [scheme isEqualToString:@"http"] || [scheme isEqualToString:@"https"];
}

/// Cancels a prefetch on a global queue, never on the calling (main) thread. SJMediaCacheServer
/// takes its reader locks in one order to cancel and in the opposite order when a download of
/// that prefetch ends: a cancel that met one on the main thread froze the app until iOS killed it.
/// Off the main thread such a collision holds up that prefetch only.
static void FVPCancelPrefetchTask(id<MCSPrefetchTask> _Nullable task) {
  if (task == nil) {
    return;
  }
  // A player for the same video often follows, and reads what the prefetch has written so far.
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
    [task cancel];
  });
}

/// SJMediaCacheServer 2.3.99 never closes the file it wrote a segment to: every downloaded segment
/// kept one open until the app ended, and an app may have some thousands (4,864 on an iPhone 13).
/// This closes it where the library closes what it read from. Neither happens while somebody still
/// reads or writes the segment, and a download that goes on opens the file again at its end.
static void FVPCloseWrittenSegments(void) {
  static dispatch_once_t onceToken;
  dispatch_once(&onceToken, ^{
    Method closeRead = class_getInstanceMethod(MCSAssetContent.class, @selector(closeRead));
    void (*original)(id, SEL) = (void (*)(id, SEL))method_getImplementation(closeRead);
    method_setImplementation(closeRead, imp_implementationWithBlock(^(MCSAssetContent *content) {
                               [content closeWrite];
                               original(content, @selector(closeRead));
                             }));
  });
}

/// How long the local server may take to listen again before its restart is tried anew.
static NSTimeInterval const FVPServerRestartTimeout = 2;

/// Lets SJMediaCacheServer 2.3.99 restart its local server without holding that server's lock, and
/// gives up on a listener that does not get ready. The library waited for it inside the lock and
/// without a time limit, while the queue that reports it ready can wait for the same lock: the
/// server was then gone and no video played until the app was started again. Such restarts are not
/// rare: in 5 of 37 launches of an iPhone 13 the library's self-check failed with ENOBUFS 4 s after
/// the start, and it replaced a server that worked.
static void FVPRestartServerOutsideItsLock(void) {
  static dispatch_once_t onceToken;
  dispatch_once(&onceToken, ^{
    SEL start = NSSelectorFromString(@"_startServerWithPort:");
    SEL restartSoon = NSSelectorFromString(@"_setNeedsRestartServer");
    Method restart = class_getInstanceMethod(MCTcpSocketServer.class,
                                             NSSelectorFromString(@"_restartServer"));
    // The library calls it inside the lock, with the old listener cancelled.
    method_setImplementation(restart, imp_implementationWithBlock(^(MCTcpSocketServer *server) {
      [server setValue:@NO forKey:@"mShouldRestartServer"];
      dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        dispatch_block_t giveUp = dispatch_block_create(0, ^{
          @synchronized(server) {
            nw_listener_t listener = [server valueForKey:@"mListener"];
            if (listener != nil) {
              nw_listener_cancel(listener);  // ends the wait below
              [server setValue:nil forKey:@"mListener"];
            }
            ((void (*)(id, SEL))objc_msgSend)(server, restartSoon);
          }
        });
        dispatch_after(
            dispatch_time(DISPATCH_TIME_NOW, (int64_t)(FVPServerRestartTimeout * NSEC_PER_SEC)),
            dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), giveUp);
        // The same port, which the videos already loaded ask.
        ((void (*)(id, SEL, uint16_t))objc_msgSend)(server, start, server.port);
        dispatch_block_cancel(giveUp);
      });
    }));
  });
}

/// Bumped whenever the variant selection policy changes in a way that makes previously cached
/// assets undesirable. SJMediaCacheServer pins the variant it selected for an asset when it first
/// writes the asset's proxy playlist, so assets cached under an older policy would keep their old
/// variant for as long as they stay cached. Version 1: SJ's default (always the middle variant,
/// which is the LOWER of the two variants our backend produces) was replaced by bandwidth-aware
/// selection.
static NSInteger const FVPVariantPolicyVersion = 1;
static NSString *const FVPVariantPolicyVersionKey = @"FVPVideoPlayerCacheVariantPolicyVersion";

/// Upstream responses smaller than this are dominated by latency (playlists, keys) and are not
/// used for the throughput estimate.
static int64_t const FVPMinBytesForThroughputSample = 200 * 1024;

/// Request property: the bytes received by all downloads when this one began.
static NSString *const FVPReceivedBytesAtStartKey = @"FVPReceivedBytesAtStart";

/// Only this share of the estimated throughput is considered available for one video, to leave
/// room for estimate errors and for prefetches running in parallel.
static double const FVPBandwidthFraction = 0.6;

/// On a connection slower than this, in bits per second, a video starts in its lowest quality: the
/// first segment of a 720p one takes 1.2-1.7 s there, and more below. Of 27,674 downloads measured
/// on Wi-Fi 0.2% were slower.
static double const FVPSlowConnection = 8e6;

/// The first download after a start is often measured too slow. Two seldom are.
static NSInteger const FVPMinSamplesOfSlowConnection = 2;

/// The lowest quality has to be this much smaller for a video to start in it.
static double const FVPMaxShareOfLowQuality = 0.8;

/// How many videos' lowest qualities are remembered.
static NSUInteger const FVPMaxLowPlaylists = 1000;

/// The estimate the app went to the background with, for the first videos of the next launch: until
/// something is measured they load the highest variant, on a slow connection for 10 s and more.
static NSString *const FVPSavedEstimateKey = @"FVPVideoPlayerSavedThroughputEstimate";
static NSTimeInterval const FVPSavedEstimateMaxAge = 30 * 60;

/// Cached assets not read for this long are evicted.
static NSTimeInterval const FVPCacheMaxDiskAge = 7 * 24 * 60 * 60;

/// The cache shrinks to keep at least this much free disk space on the device.
static NSUInteger const FVPCacheReservedFreeDiskSpace = 512 * 1024 * 1024;

/// How often SJMediaCacheServer checks the cache's size and age limits. Each check reads the
/// attributes of every cached file, about 2.5 s of CPU on an iPhone 13 used for a day, and its
/// default is every 30 s. Running out of space still trims at once.
static NSTimeInterval const FVPCacheCheckInterval = 5 * 60;

/// Prefetch (cache warming) tasks allowed to run at once. SJMediaCacheServer defaults to 1, which
/// cannot keep a data window of 6-8 videos warm ahead of a user swiping every few seconds.
static NSInteger const FVPMaxConcurrentPrefetchCount = 2;

/// The CDN's edge keeps a file in blocks of this size, each from the first request for a byte of it
/// on. It uses them only for requests with a range: one for the whole file goes to the origin.
static NSUInteger const FVPEdgeBlockSize = 1024 * 1024;

/// How many files' lengths are remembered: those of some hundred tiles.
static NSUInteger const FVPMaxLengthsAtEdge = 1000;

/// How many playlists are kept for videos that may be opened: two for each of some hundred tiles.
static NSUInteger const FVPMaxKeptPlaylists = 400;

/// The cache server asks for the files begun ahead sooner than this, or not at all.
static int64_t const FVPAheadTime = 2 * NSEC_PER_SEC;

/// Request property: sent by this file, not by the cache server.
static NSString *const FVPIsOwnRequestKey = @"FVPIsOwnRequest";

static NSString *FVPByteRange(NSUInteger first, NSUInteger last) {
  return [NSString stringWithFormat:@"bytes=%lu-%lu", (unsigned long)first, (unsigned long)last];
}

/// Stands for a video's own name in `qualityPlaylistPaths`.
static NSString *const FVPVideoNamePlaceholder = @"{name}";

/// A download begun before the cache server asks for its file. What arrives waits for the delegate
/// the server then brings. To that it is a download of the whole file, also in parts.
@interface FVPDownloadAhead : NSObject <MCSDownloadTask, MCSDownloadTaskDelegate>
@property(nonatomic, strong) NSURLSessionTask<MCSDownloadTask> *task;
/// The request for the whole file. By a range in it the server would store a part.
@property(nonatomic, copy) NSURLRequest *originalRequest;
/// The download of what follows the block `task` asks for, if it asks for one.
@property(atomic, strong, nullable) FVPDownloadAhead *rest;
/// Called with the text of a playlist once it is there. To be set before `task`.
@property(nonatomic, copy, nullable) void (^textHandler)(NSString *);
@property(nonatomic) float priority;
@end

@implementation FVPDownloadAhead {
  /// Suspended until the delegate is known.
  dispatch_queue_t _queue;
  id<MCSDownloadTaskDelegate> _delegate;
  /// Whether the file goes on after what `task` was answered.
  BOOL _hasRest;
  /// What arrived, for `textHandler`.
  NSMutableData *_text;
}

- (instancetype)init {
  self = [super init];
  if (self) {
    _queue = dispatch_queue_create("video_player.download_ahead",
                                   dispatch_queue_attr_make_with_qos_class(
                                       DISPATCH_QUEUE_SERIAL, QOS_CLASS_USER_INITIATED, 0));
    dispatch_suspend(_queue);
  }
  return self;
}

/// Hands everything to `delegate`, or lets it go. To be called once.
- (void)continueWithDelegate:(nullable id<MCSDownloadTaskDelegate>)delegate {
  _delegate = delegate;
  dispatch_resume(_queue);
}

- (NSURLRequest *)currentRequest {
  return self.task.currentRequest;
}

- (void)setPriority:(float)priority {
  self.task.priority = priority;
  self.rest.priority = priority;
}

- (void)cancel {
  [self.task cancel];
  [self.rest cancel];
}

- (void)downloadTask:(id<MCSDownloadTask>)task
    willPerformHTTPRedirectionWithNewRequest:(NSURLRequest *)request {
  dispatch_async(_queue, ^{
    [self->_delegate downloadTask:self willPerformHTTPRedirectionWithNewRequest:request];
  });
}

- (void)downloadTask:(id<MCSDownloadTask>)task
    didReceiveResponse:(id<MCSDownloadResponse>)response {
  dispatch_async(_queue, ^{
    if (task == self.rest) {
      return;
    }
    self->_hasRest = self.rest != nil && NSMaxRange(response.range) < response.totalLength;
    [self->_delegate
              downloadTask:self
        didReceiveResponse:[[MCSDownloadResponse alloc]
                               initWithOriginalRequest:self.originalRequest
                                        currentRequest:response.currentRequest
                                            statusCode:200
                                         pathExtension:response.pathExtension
                                           totalLength:response.totalLength
                                                 range:NSMakeRange(0, response.totalLength)
                                           contentType:response.contentType]];
  });
}

- (void)downloadTask:(id<MCSDownloadTask>)task didReceiveData:(NSData *)data {
  if (self.textHandler != nil) {
    _text = _text ?: [NSMutableData data];
    [_text appendData:data];
  }
  dispatch_async(_queue, ^{
    [self->_delegate downloadTask:self didReceiveData:data];
  });
}

- (void)downloadTask:(id<MCSDownloadTask>)task didCompleteWithError:(NSError *)error {
  if (self.textHandler != nil && error == nil) {
    self.textHandler([[NSString alloc] initWithData:_text ?: [NSData data]
                                           encoding:NSUTF8StringEncoding]
                         ?: @"");
  }
  self.textHandler = nil;
  dispatch_async(_queue, ^{
    if (task != self.rest) {
      if (error == nil && self->_hasRest) {
        [self.rest continueWithDelegate:self];
        return;
      }
      // Its queue has to go on before it is freed.
      [self.rest cancel];
      [self.rest continueWithDelegate:nil];
    }
    [self->_delegate downloadTask:self didCompleteWithError:error];
    // They hold each other.
    self->_delegate = nil;
    self.rest = nil;
  });
}
@end

/// The cache server's downloader. A request of the server's goes on with the download begun ahead
/// for it, if there is one.
@interface FVPDownload : MCSDownload
@end

@implementation FVPDownload {
  /// Guarded by self.
  NSMutableDictionary<NSURL *, FVPDownloadAhead *> *_downloadsAhead;
  /// Those of them that wait until their video is opened, the oldest first. Guarded by self.
  NSMutableOrderedSet<NSURL *> *_keptPlaylists;
}

- (nullable id<MCSDownloadTask>)downloadWithRequest:(NSURLRequest *)request
                                           priority:(float)priority
                                           delegate:(id<MCSDownloadTaskDelegate>)delegate {
  FVPDownloadAhead *ahead = [request valueForHTTPHeaderField:@"Range"] == nil
                                ? [self takeDownloadAheadForURL:request.URL]
                                : nil;
  if (ahead == nil) {
    return [super downloadWithRequest:request priority:priority delegate:delegate];
  }
  // It sees every request of the server's.
  self.requestHandler([request mutableCopy]);
  ahead.priority = priority;
  [ahead continueWithDelegate:delegate];
  return ahead;
}

/// Begins the download of a file the cache server is about to ask for. If its `length` is known (not
/// 0), the CDN's edge has it, and it is asked for in the edge's blocks.
- (void)beginAhead:(NSURLRequest *)request length:(NSUInteger)length {
  NSURL *url = request.URL;
  @synchronized(self) {
    if (_downloadsAhead[url] != nil) {
      return;
    }
    FVPDownloadAhead *ahead = nil;
    FVPDownloadAhead *last = nil;
    for (NSUInteger start = 0; start == 0 || start < length; start += FVPEdgeBlockSize) {
      NSString *range =
          length > 0 ? FVPByteRange(start, MIN(start + FVPEdgeBlockSize, length) - 1) : nil;
      FVPDownloadAhead *part = [self downloadAheadWithRequest:request range:range textHandler:nil];
      last.rest = part;
      last = part;
      ahead = ahead ?: part;
    }
    [self addDownloadAhead:ahead];
  }
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, FVPAheadTime),
                 dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
                   [self dropDownloadAheadForURL:url];
                 });
}

/// Downloads a playlist for a video that may be opened: it waits until the cache server asks for it.
/// Returns NO if it was begun before.
- (BOOL)keepPlaylist:(NSURLRequest *)request textHandler:(void (^)(NSString *text))textHandler {
  @synchronized(self) {
    if (_downloadsAhead[request.URL] != nil) {
      return NO;
    }
    [self addDownloadAhead:[self downloadAheadWithRequest:request
                                                    range:nil
                                              textHandler:textHandler]];
    _keptPlaylists = _keptPlaylists ?: [NSMutableOrderedSet orderedSet];
    [_keptPlaylists addObject:request.URL];
    if (_keptPlaylists.count > FVPMaxKeptPlaylists) {
      [self dropDownloadAheadForURL:_keptPlaylists.firstObject];
    }
  }
  return YES;
}

- (void)addDownloadAhead:(FVPDownloadAhead *)ahead {
  _downloadsAhead = _downloadsAhead ?: [NSMutableDictionary dictionary];
  _downloadsAhead[ahead.originalRequest.URL] = ahead;
}

- (FVPDownloadAhead *)downloadAheadWithRequest:(NSURLRequest *)request
                                         range:(nullable NSString *)range
                                   textHandler:(nullable void (^)(NSString *))textHandler {
  NSMutableURLRequest *part = [request mutableCopy];
  [part setValue:range forHTTPHeaderField:@"Range"];
  FVPDownloadAhead *ahead = [[FVPDownloadAhead alloc] init];
  ahead.originalRequest = request;
  ahead.textHandler = textHandler;
  ahead.task = (id)[super downloadWithRequest:part
                                     priority:NSURLSessionTaskPriorityDefault
                                     delegate:ahead];
  return ahead;
}

- (nullable FVPDownloadAhead *)takeDownloadAheadForURL:(NSURL *)url {
  @synchronized(self) {
    FVPDownloadAhead *ahead = _downloadsAhead[url];
    if (ahead == nil) {
      return nil;
    }
    [_downloadsAhead removeObjectForKey:url];
    [_keptPlaylists removeObject:url];
    if (ahead.task.error == nil) {
      return ahead;
    }
    [ahead continueWithDelegate:nil];
    return nil;
  }
}

- (void)dropDownloadAheadForURL:(NSURL *)url {
  FVPDownloadAhead *ahead = [self takeDownloadAheadForURL:url];
  [ahead cancel];
  [ahead continueWithDelegate:nil];
}

/// The cache server has chosen a quality of the video called `name`, whose first segment is at `url`.
- (void)dropDownloadsAheadOfVideo:(NSString *)name exceptForURL:(NSURL *)url {
  @synchronized(self) {
    for (NSURL *other in _downloadsAhead.allKeys) {
      if ([other.pathComponents containsObject:name] && ![other isEqual:url]) {
        [self dropDownloadAheadForURL:other];
      }
    }
  }
}
@end

@interface FVPVideoPlayerCacheManager ()
/// The two places where videos had the playlist of their quality last, seen from the master
/// playlist.
@property(atomic, copy) NSArray<NSString *> *qualityPlaylistPaths;
/// The lengths of the segments of which the CDN's edge was asked for every block.
@property(nonatomic, readonly) NSCache<NSURL *, NSNumber *> *lengthsAtEdge;
/// The first segments of the videos whose playlists were kept, by the videos' addresses.
@property(nonatomic, readonly) NSCache<NSURL *, NSURL *> *firstSegments;
/// The playlist of the lowest quality of each video whose own quality was chosen on a slow
/// connection, by the video's address.
@property(nonatomic, readonly) NSCache<NSString *, NSURL *> *lowPlaylists;
/// The videos that are asked for to start low, by their addresses.
@property(nonatomic, readonly) NSCache<NSString *, NSNumber *> *videosStartingLow;
/// The place where a video had the playlist of its lowest quality last, seen from the master
/// playlist.
@property(atomic, copy, nullable) NSString *lowPlaylistPath;
/// Preloads of low starts whose turn has not come. The cache server, which runs prefetches in turn,
/// does not know of them before their playlists are loaded. Main thread only, as the next one.
@property(nonatomic, readonly) NSMutableArray<void (^)(FVPVideoPlayerCacheManager *,
                                                        dispatch_block_t done)> *waitingLowPreloads;
@property(nonatomic) NSInteger runningLowPreloadCount;
@property(nonatomic, strong) FVPVideoPlayerOptions *videoPlayerOptions;
/// Outstanding data-only cache-warming prefetches, keyed by the original asset URL string, so
/// `cancelPreloadForURL:` can cancel a specific in-flight prefetch. These never back a
/// VideoPlayerController/decoder; see `preloadURL:segmentCount:httpHeaders:completion:`.
@property(nonatomic, strong) NSMutableDictionary<NSString *, id<MCSPrefetchTask>> *prefetchTasksByURL;
@end

@implementation FVPVideoPlayerCacheManager {
  os_unfair_lock _networkLock;
  /// Exponentially weighted moving average of upstream throughput, in bits per second. 0 while
  /// unknown. Guarded by _networkLock.
  double _estimatedBitsPerSecond;
  /// How many downloads the estimate is made of. Guarded by _networkLock.
  NSInteger _sampleCount;
  /// What all downloads of the cache server received since the app started.
  atomic_llong _receivedBytes;
  /// Guarded by _networkLock.
  FVPNetworkKind _networkKind;
  /// Whether the kind of network was not known yet since the app started. Guarded by _networkLock.
  BOOL _isFirstNetwork;
  nw_path_monitor_t _pathMonitor;
  /// Whether SJMediaCacheServer's local server listens. Set on cacheServerStartQueue.
  atomic_bool _cacheServerRunning;
  /// Whether a start is queued or running, so that one that hangs is not queued again.
  atomic_bool _cacheServerStarting;
}

- (instancetype)init {
  self = [super init];
  if (self) {
    _networkLock = OS_UNFAIR_LOCK_INIT;
    _networkKind = FVPNetworkKindUnknown;
    _isFirstNetwork = YES;
    _videoPlayerOptions = [[FVPVideoPlayerOptions alloc] init];
    _prefetchTasksByURL = [NSMutableDictionary dictionary];
    // Videos made before 2026 have it beside the master playlist.
    _qualityPlaylistPaths = @[ @"720p/{name}_720.m3u8", @"{name}_720.m3u8" ];
    _lengthsAtEdge = [[NSCache alloc] init];
    _lengthsAtEdge.countLimit = FVPMaxLengthsAtEdge;
    _firstSegments = [[NSCache alloc] init];
    _firstSegments.countLimit = FVPMaxLengthsAtEdge;
    _lowPlaylists = [[NSCache alloc] init];
    _lowPlaylists.countLimit = FVPMaxLowPlaylists;
    _videosStartingLow = [[NSCache alloc] init];
    _videosStartingLow.countLimit = FVPMaxLowPlaylists;
    _waitingLowPreloads = [NSMutableArray array];

    [self startNetworkMonitoring];
#if TARGET_OS_IOS
    [[NSNotificationCenter defaultCenter] addObserver:self
                                             selector:@selector(saveEstimate)
                                                 name:UIApplicationDidEnterBackgroundNotification
                                               object:nil];
#endif
    // The first use of SJMediaCacheServer opens its database and counts its rows, which ran on the
    // main thread at plugin registration, during launch.
    dispatch_async(FVPVideoPlayerCacheManager.cacheServerStartQueue, ^{
      // The library's downloader is of the class that is asked for it first.
      [FVPDownload shared];
      FVPCloseWrittenSegments();
      FVPRestartServerOutsideItsLock();
      SJMediaCacheServer *server = SJMediaCacheServer.shared;
      // Listens on 127.0.0.1. The library's default, the Wi-Fi address (for AirPlay), is gone once
      // the Wi-Fi is, and every device in the same network could use the server.
      server.enableAirPlaySupport = NO;
      server.maxConcurrentPrefetchCount = FVPMaxConcurrentPrefetchCount;
      server.cacheMaxDiskAge = FVPCacheMaxDiskAge;
      server.cacheReservedFreeDiskSpace = FVPCacheReservedFreeDiskSpace;
      MCSCacheManager.shared.checkInterval = FVPCacheCheckInterval;
      [self installVariantSelection];
      [self purgeCacheFromOlderVariantPolicyIfNeeded];
    });
    [self startCacheServerIfNeeded];
  }
  return self;
}

+ (dispatch_queue_t)cacheServerStartQueue {
  static dispatch_queue_t queue;
  static dispatch_once_t onceToken;
  dispatch_once(&onceToken, ^{
    queue = dispatch_queue_create("video_player.cache_server_start",
                                  dispatch_queue_attr_make_with_qos_class(
                                      DISPATCH_QUEUE_SERIAL, QOS_CLASS_USER_INITIATED, 0));
  });
  return queue;
}

/// Starts SJMediaCacheServer's local server on cacheServerStartQueue. Its start waits for the
/// listener without a time limit, which blocked the main thread at the first player or preload.
/// Until it listens, players and preloads skip the cache; the next one tries a failed start again.
- (void)startCacheServerIfNeeded {
  if (atomic_load(&_cacheServerRunning) || atomic_exchange(&_cacheServerStarting, true)) {
    return;
  }
  __weak typeof(self) weakSelf = self;
  dispatch_async(FVPVideoPlayerCacheManager.cacheServerStartQueue, ^{
    // SJMediaCacheServer has no start call: asking for a proxy URL starts the server, and the URL
    // comes back unchanged when that failed.
    NSURL *probe = [NSURL URLWithString:@"https://localhost/start.m3u8"];
    BOOL running = ![[SJMediaCacheServer.shared proxyURLFromURL:probe] isEqual:probe];
    typeof(self) strongSelf = weakSelf;
    if (strongSelf == nil) {
      return;
    }
    atomic_store(&strongSelf->_cacheServerRunning, running);
    atomic_store(&strongSelf->_cacheServerStarting, false);
  });
}

- (void)dealloc {
  if (_pathMonitor != nil) {
    nw_path_monitor_cancel(_pathMonitor);
  }
}

#pragma mark - Variant selection

/// SJMediaCacheServer proxies exactly one variant of a multivariant playlist, so AVPlayer cannot
/// switch quality during playback. Without a handler SJ always picks `streams[count / 2]`; with
/// the two variants our backend produces (720 first, 540 second) that is always the lower one.
/// Pick the best variant the network can sustain instead.
- (void)installVariantSelection {
  __weak typeof(self) weakSelf = self;
  MCSAssetManager.shared.variantStreamSelectionHandler =
      ^id<HLSVariantStream> _Nullable(NSArray<id<HLSVariantStream>> *variantStreams,
                                      NSURL *originalURL, NSURL *currentURL) {
        typeof(self) strongSelf = weakSelf;
        if (strongSelf == nil || variantStreams.count == 0) {
          return nil;
        }
        NSMutableArray<NSNumber *> *peak = [NSMutableArray arrayWithCapacity:variantStreams.count];
        NSMutableArray<NSNumber *> *average =
            [NSMutableArray arrayWithCapacity:variantStreams.count];
        for (id<HLSVariantStream> stream in variantStreams) {
          [peak addObject:@(stream.bandwidth)];
          [average addObject:@(stream.averageBandwidth)];
        }
        double estimate = 0;
        FVPNetworkKind kind = FVPNetworkKindUnknown;
        [strongSelf readEstimate:&estimate kind:&kind];
        NSInteger index =
            [FVPVideoPlayerCacheManager indexOfPreferredVariantWithBandwidths:peak
                                                            averageBandwidths:average
                                                       estimatedBitsPerSecond:estimate
                                                                  networkKind:kind];
        id<HLSVariantStream> selected = variantStreams[(NSUInteger)index];
        [strongSelf rememberLowQualityOf:variantStreams
                                   below:selected
                                ofVideo:originalURL
                                      at:currentURL];
        if (os_log_debug_enabled(FVPVideoPipelineLog())) {
          NSMutableArray<NSString *> *ladder =
              [NSMutableArray arrayWithCapacity:variantStreams.count];
          for (id<HLSVariantStream> stream in variantStreams) {
            [ladder addObject:[NSString stringWithFormat:@"%@@%lu", stream.resolution ?: @"?",
                                                         (unsigned long)stream.bandwidth]];
          }
          os_log_debug(FVPVideoPipelineLog(),
                       "variant res=%{public}@ bw=%lu of=%lu est=%.0f kind=%ld file=%{public}@ "
                       "ladder=%{public}@",
                       selected.resolution ?: @"?", (unsigned long)selected.bandwidth,
                       (unsigned long)variantStreams.count, estimate, (long)kind,
                       originalURL.lastPathComponent, [ladder componentsJoinedByString:@","]);
        }
        return selected;
      };

  // Downloads running side by side share the connection: measured alone, each of three shows a third
  // of it. So a download counts everything that arrived while it ran.
  SJMediaCacheServer.shared.requestHandler = ^(NSMutableURLRequest *request) {
    // The CDN keeps a copy of a file for each kind of encoding asked for. AVPlayer asks with these,
    // a preload would with others, and the player then found none of what the preload had fetched.
    BOOL isPlaylist = [request.URL.pathExtension isEqualToString:@"m3u8"];
    [request setValue:isPlaylist ? @"gzip" : @"identity" forHTTPHeaderField:@"Accept-Encoding"];
    typeof(self) strongSelf = weakSelf;
    if (strongSelf != nil) {
      [NSURLProtocol setProperty:@(atomic_load(&strongSelf->_receivedBytes))
                          forKey:FVPReceivedBytesAtStartKey
                       inRequest:request];
      [strongSelf askAheadOfPlaylistRequest:request];
    }
  };
  // The library's only callback for received data. The data is stored as it is.
  SJMediaCacheServer.shared.writeDataEncryptor =
      ^NSData *(NSURLRequest *request, NSUInteger offset, NSData *data) {
        typeof(self) strongSelf = weakSelf;
        if (strongSelf != nil) {
          atomic_fetch_add(&strongSelf->_receivedBytes, (long long)data.length);
        }
        return data;
      };

  SJMediaCacheServer.shared.metricsHandler =
      ^(NSURLSession *session, NSURLSessionTask *task, NSURLSessionTaskMetrics *metrics) {
        int64_t bytes = task.countOfBytesReceived;
        NSTimeInterval seconds = metrics.taskInterval.duration;
        // Counts the proxy's downloads (playback and prefetch) for the app's developer tools.
        // The proxy's own disk cache hits never reach the session, so these are network bytes.
        NSURL *url = task.originalRequest.URL;
        NSURLSessionTaskTransactionMetrics *lastTransaction =
            metrics.transactionMetrics.lastObject;
        if (url != nil &&
            !(lastTransaction != nil && lastTransaction.resourceFetchType ==
                                            NSURLSessionTaskMetricsResourceFetchTypeLocalCache)) {
          [FVPPlaybackMetrics.sharedInstance recordTransferForURL:url
                                                            bytes:bytes
                                                       durationMs:(int64_t)(seconds * 1000)];
        }
        os_log_debug(FVPVideoPipelineLog(), "upstream file=%{public}@ bytes=%lld ms=%.0f",
                     task.originalRequest.URL.lastPathComponent, bytes, seconds * 1000);
        typeof(self) strongSelf = weakSelf;
        [strongSelf askForOtherBlocksAfterTask:task];
        NSNumber *receivedAtStart =
            [NSURLProtocol propertyForKey:FVPReceivedBytesAtStartKey inRequest:task.originalRequest];
        if (strongSelf == nil || receivedAtStart == nil || seconds <= 0.02) {
          return;
        }
        int64_t arrived = atomic_load(&strongSelf->_receivedBytes) - receivedAtStart.longLongValue;
        if (arrived >= FVPMinBytesForThroughputSample) {
          [strongSelf addThroughputSampleBitsPerSecond:(double)arrived * 8.0 / seconds];
        }
      };
}

/// A video needs its master playlist, the playlist of a quality and the first segment, each of which
/// names the next: three waits, of 0.2-0.4 s each for what the CDN's edge does not hold. The names
/// follow from the master's, so the other two are begun with it, in both places where videos had
/// them last, and the library goes on with them when it asks. Were they elsewhere, the segment is
/// begun with the playlist the master named.
- (void)askAheadOfPlaylistRequest:(NSURLRequest *)request {
  NSURL *url = request.URL;
  if (![url.pathExtension isEqualToString:@"m3u8"] ||
      [NSURLProtocol propertyForKey:FVPIsOwnRequestKey inRequest:request] != nil) {
    return;
  }
  NSURL *folder = url.URLByDeletingLastPathComponent;
  NSString *folderName = folder.lastPathComponent;
  NSString *file = url.lastPathComponent;
  if ([file.stringByDeletingPathExtension isEqualToString:folderName]) {
    __weak typeof(self) weakSelf = self;
    BOOL startsLow = [self isConnectionSlow] &&
                     [self.videosStartingLow objectForKey:url.absoluteString] != nil;
    // Not here, which would hold up the request that is about to be sent.
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
      [weakSelf askForFilesOfVideo:url startsLow:startsLow];
    });
    return;
  }

  // The playlist of a quality, in a folder of its own (720p) or beside the master playlist
  // (<name>_720). Anything else says nothing about other videos.
  NSString *name;
  NSString *path;
  NSURL *videoFolder = folder;
  if (folderName.integerValue > 0 && [folderName hasSuffix:@"p"]) {
    videoFolder = folder.URLByDeletingLastPathComponent;
    name = videoFolder.lastPathComponent;
    path = [folderName stringByAppendingPathComponent:file];
  } else if ([file hasPrefix:[folderName stringByAppendingString:@"_"]]) {
    name = folderName;
    path = file;
  } else {
    return;
  }
  NSURL *segment = [self firstSegmentOfPlaylist:url];
  path = [path stringByReplacingOccurrencesOfString:name withString:FVPVideoNamePlaceholder];
  NSString *video = [[videoFolder URLByAppendingPathComponent:name]
                        URLByAppendingPathExtension:@"m3u8"]
                        .absoluteString;
  // Such a video loads two qualities, and only the low one's first segment.
  BOOL startsLow = [self.videosStartingLow objectForKey:video] != nil;
  if (startsLow && [url.absoluteString
                       isEqualToString:[self.lowPlaylists objectForKey:video].absoluteString]) {
    self.lowPlaylistPath = path;
    [FVPDownload.shared beginAhead:[self requestForURL:segment] length:0];
    return;
  }
  if (!startsLow) {
    [FVPDownload.shared dropDownloadsAheadOfVideo:name exceptForURL:segment];
  }
  NSArray<NSString *> *knownPaths = self.qualityPlaylistPaths;
  if ([knownPaths[0] isEqualToString:path]) {
    return;
  }
  self.qualityPlaylistPaths = @[ path, knownPaths[0] ];
  if (!startsLow && ![knownPaths containsObject:path]) {
    [FVPDownload.shared beginAhead:[self requestForURL:segment] length:0];
  }
}

/// Begins the downloads of the playlist of a quality and the first segment of the video at `url`,
/// which the library loads. One that starts low needs the first segment of its lowest quality
/// instead.
- (void)askForFilesOfVideo:(NSURL *)url startsLow:(BOOL)startsLow {
  NSURL *folder = url.URLByDeletingLastPathComponent;
  NSString *lowPath = startsLow ? self.lowPlaylistPath : nil;
  if (lowPath != nil) {
    NSURL *lowPlaylistURL = [self playlistAtPath:lowPath ofVideo:folder];
    [FVPDownload.shared beginAhead:[self requestForURL:lowPlaylistURL] length:0];
    [FVPDownload.shared
        beginAhead:[self requestForURL:[self firstSegmentOfPlaylist:lowPlaylistURL]]
            length:0];
  }
  NSURL *keptSegment = [self.firstSegments objectForKey:url];
  if (keptSegment != nil) {
    if (!startsLow) {
      [self beginFirstSegment:keptSegment];
    }
    return;
  }
  for (NSString *path in self.qualityPlaylistPaths) {
    NSURL *playlistURL = [self playlistAtPath:path ofVideo:folder];
    [FVPDownload.shared beginAhead:[self requestForURL:playlistURL] length:0];
    if (!startsLow) {
      [self beginFirstSegment:[self firstSegmentOfPlaylist:playlistURL]];
    }
  }
}

- (void)beginFirstSegment:(NSURL *)segment {
  [FVPDownload.shared beginAhead:[self requestForURL:segment]
                          length:[self.lengthsAtEdge objectForKey:segment].unsignedIntegerValue];
}

/// Fetches the playlists of a video that may be opened, which the cache server then finds here, and
/// has the CDN's edge fetch the first segment they name. Each names the next, and a tile is often
/// tapped before the last of them is there, so the files in both places where videos had them last
/// are asked for with the master playlist, as in `askAheadOfPlaylistRequest:`.
- (void)keepPlaylistsOfVideo:(NSURL *)url {
  NSURL *folder = url.URLByDeletingLastPathComponent;
  NSMutableArray<NSURL *> *likelyPlaylists = [NSMutableArray array];
  for (NSString *path in self.qualityPlaylistPaths) {
    [likelyPlaylists addObject:[self playlistAtPath:path ofVideo:folder]];
  }
  __weak typeof(self) weakSelf = self;
  BOOL begun = [FVPDownload.shared
      keepPlaylist:[self requestForURL:url]
       textHandler:^(NSString *master) {
         NSURL *playlistURL = [weakSelf preferredQualityInMasterPlaylist:master atURL:url];
         for (NSURL *likelyPlaylist in likelyPlaylists) {
           if (![likelyPlaylist isEqual:playlistURL]) {
             [FVPDownload.shared dropDownloadAheadForURL:likelyPlaylist];
           }
         }
         if (playlistURL != nil && ![likelyPlaylists containsObject:playlistURL]) {
           [weakSelf keepQualityPlaylist:playlistURL ofVideo:url];
         }
       }];
  if (!begun) {
    return;
  }
  for (NSURL *likelyPlaylist in likelyPlaylists) {
    [self keepQualityPlaylist:likelyPlaylist ofVideo:url];
  }
}

- (void)keepQualityPlaylist:(NSURL *)playlistURL ofVideo:(NSURL *)url {
  NSURL *likelySegment = [self firstSegmentOfPlaylist:playlistURL];
  __weak typeof(self) weakSelf = self;
  [FVPDownload.shared
      keepPlaylist:[self requestForURL:playlistURL]
       textHandler:^(NSString *playlist) {
         typeof(self) strongSelf = weakSelf;
         NSURL *segment = [FVPLowStart addressesInPlaylist:playlist atURL:playlistURL].firstObject;
         if (strongSelf == nil || segment == nil) {
           return;
         }
         [strongSelf.firstSegments setObject:segment forKey:url];
         if (![segment isEqual:likelySegment]) {
           [strongSelf askEdgeForSegment:segment];
         }
       }];
  [self askEdgeForSegment:likelySegment];
}

/// Has the CDN's edge fetch a first segment: one byte of each of its first two blocks, then of the
/// others, see `askForOtherBlocksAfterTask:`. Over half of them have a second block; the edge
/// refuses the byte of one that is not there.
- (void)askEdgeForSegment:(NSURL *)segment {
  for (NSUInteger start = 0; start <= FVPEdgeBlockSize; start += FVPEdgeBlockSize) {
    NSMutableURLRequest *block = [self requestForURL:segment];
    [block setValue:FVPByteRange(start, start) forHTTPHeaderField:@"Range"];
    [self send:block];
  }
}

/// The quality that the cache server is going to choose, see `installVariantSelection`.
- (nullable NSURL *)preferredQualityInMasterPlaylist:(NSString *)master atURL:(NSURL *)url {
  NSMutableArray<NSNumber *> *peak = [NSMutableArray array];
  NSMutableArray<NSNumber *> *average = [NSMutableArray array];
  for (NSString *line in [FVPLowStart linesOfPlaylist:master]) {
    if ([line hasPrefix:@"#EXT-X-STREAM-INF:"]) {
      NSInteger (^bandwidth)(NSString *) = ^(NSString *pattern) {
        NSRange range = [line rangeOfString:pattern options:NSRegularExpressionSearch];
        return range.location == NSNotFound ? 0 : [line substringWithRange:range].integerValue;
      };
      [peak addObject:@(bandwidth(@"(?<=[:,]BANDWIDTH=)\\d+"))];
      [average addObject:@(bandwidth(@"(?<=AVERAGE-BANDWIDTH=)\\d+"))];
    }
  }
  NSArray<NSURL *> *addresses = [FVPLowStart addressesInPlaylist:master atURL:url];
  if (peak.count == 0 || addresses.count != peak.count) {
    return nil;
  }
  double estimate = 0;
  FVPNetworkKind kind = FVPNetworkKindUnknown;
  [self readEstimate:&estimate kind:&kind];
  return addresses[(NSUInteger)[FVPVideoPlayerCacheManager
      indexOfPreferredVariantWithBandwidths:peak
                          averageBandwidths:average
                     estimatedBitsPerSecond:estimate
                                networkKind:kind]];
}

/// Once `task` had the edge fetch the first block of a segment, its answer says how long that is, and
/// one byte has the edge fetch each block after the second too.
- (void)askForOtherBlocksAfterTask:(NSURLSessionTask *)task {
  NSURLRequest *request = task.originalRequest;
  if ([NSURLProtocol propertyForKey:FVPIsOwnRequestKey inRequest:request] == nil ||
      ![[request valueForHTTPHeaderField:@"Range"] isEqualToString:FVPByteRange(0, 0)]) {
    return;
  }
  // "bytes 0-0/1677336"; none if there is no such file.
  NSString *range =
      [(NSHTTPURLResponse *)task.response valueForHTTPHeaderField:@"Content-Range"];
  NSInteger length = [range componentsSeparatedByString:@"/"].lastObject.integerValue;
  if (length <= 0) {
    return;
  }
  [self.lengthsAtEdge setObject:@(length) forKey:request.URL];
  for (NSInteger start = 2 * FVPEdgeBlockSize; start < length; start += FVPEdgeBlockSize) {
    NSMutableURLRequest *block = [self requestForURL:request.URL];
    [block setValue:FVPByteRange(start, start) forHTTPHeaderField:@"Range"];
    [self send:block];
  }
}

- (NSURL *)playlistAtPath:(NSString *)path ofVideo:(NSURL *)folder {
  return [folder
      URLByAppendingPathComponent:[path
                                      stringByReplacingOccurrencesOfString:FVPVideoNamePlaceholder
                                                                withString:folder
                                                                               .lastPathComponent]];
}

- (NSURL *)firstSegmentOfPlaylist:(NSURL *)url {
  NSString *name = url.lastPathComponent.stringByDeletingPathExtension;
  NSString *segment =
      [name isEqualToString:@"index"] ? @"00001.ts" : [name stringByAppendingString:@"_00001.ts"];
  return [url.URLByDeletingLastPathComponent URLByAppendingPathComponent:segment];
}

- (NSMutableURLRequest *)requestForURL:(NSURL *)url {
  NSMutableURLRequest *request = [NSMutableURLRequest requestWithURL:url];
  [NSURLProtocol setProperty:@YES forKey:FVPIsOwnRequestKey inRequest:request];
  return request;
}

/// Sends a request on the library's connection and lets the answer go.
- (void)send:(NSURLRequest *)request {
  id<MCSDownloadTaskDelegate> noDelegate = nil;
  [MCSDownload.shared downloadWithRequest:request
                                 priority:NSURLSessionTaskPriorityDefault
                                 delegate:noDelegate];
}

+ (NSInteger)indexOfPreferredVariantWithBandwidths:(NSArray<NSNumber *> *)bandwidths
                                 averageBandwidths:(NSArray<NSNumber *> *)averageBandwidths
                            estimatedBitsPerSecond:(double)estimatedBitsPerSecond
                                       networkKind:(FVPNetworkKind)networkKind {
  NSUInteger count = bandwidths.count;
  if (count == 0) {
    return 0;
  }
  NSUInteger highest = 0;
  NSUInteger lowest = 0;
  for (NSUInteger i = 1; i < count; i++) {
    if (bandwidths[i].unsignedIntegerValue > bandwidths[highest].unsignedIntegerValue) {
      highest = i;
    }
    if (bandwidths[i].unsignedIntegerValue < bandwidths[lowest].unsignedIntegerValue) {
      lowest = i;
    }
  }
  if (networkKind == FVPNetworkKindConstrained) {
    // Low Data Mode: the user asked to save data.
    return (NSInteger)lowest;
  }
  if (estimatedBitsPerSecond <= 0) {
    // Nothing measured yet. Our variants need about 2-4 Mbps, which Wi-Fi and LTE/5G sustain
    // almost always. A wrong guess costs a stall; a needlessly low guess costs the quality of
    // the whole video, because the choice is permanent for a cached asset.
    return (NSInteger)highest;
  }
  double budget = estimatedBitsPerSecond * FVPBandwidthFraction;
  NSInteger best = -1;
  for (NSUInteger i = 0; i < count; i++) {
    double peak = bandwidths[i].doubleValue;
    double average = i < averageBandwidths.count ? averageBandwidths[i].doubleValue : 0;
    // AVERAGE-BANDWIDTH is what a stream needs once a few seconds are buffered; the peak
    // BANDWIDTH would rule out the higher variant on most real networks.
    double needed = average > 0 ? average : peak;
    if (needed <= budget && (best < 0 || peak > bandwidths[(NSUInteger)best].doubleValue)) {
      best = (NSInteger)i;
    }
  }
  return best >= 0 ? best : (NSInteger)lowest;
}

- (void)addThroughputSampleBitsPerSecond:(double)sample {
  os_unfair_lock_lock(&_networkLock);
  _estimatedBitsPerSecond =
      _estimatedBitsPerSecond <= 0 ? sample : 0.7 * _estimatedBitsPerSecond + 0.3 * sample;
  _sampleCount++;
  double estimate = _estimatedBitsPerSecond;
  os_unfair_lock_unlock(&_networkLock);
  os_log_debug(FVPVideoPipelineLog(), "bw sample=%.0f est=%.0f", sample, estimate);
}

- (double)estimatedBitsPerSecond {
  double estimate = 0;
  FVPNetworkKind kind = FVPNetworkKindUnknown;
  [self readEstimate:&estimate kind:&kind];
  return estimate;
}

- (void)readEstimate:(double *)estimate kind:(FVPNetworkKind *)kind {
  os_unfair_lock_lock(&_networkLock);
  *estimate = _estimatedBitsPerSecond;
  *kind = _networkKind;
  os_unfair_lock_unlock(&_networkLock);
}

- (BOOL)isConnectionSlow {
  os_unfair_lock_lock(&_networkLock);
  BOOL isSlow = _sampleCount >= FVPMinSamplesOfSlowConnection &&
                _estimatedBitsPerSecond < FVPSlowConnection;
  os_unfair_lock_unlock(&_networkLock);
  return isSlow;
}

- (void)saveEstimate {
  double estimate = 0;
  FVPNetworkKind kind = FVPNetworkKindUnknown;
  [self readEstimate:&estimate kind:&kind];
  if (estimate > 0) {
    [NSUserDefaults.standardUserDefaults setObject:@[ @(estimate), @(kind), NSDate.date ]
                                            forKey:FVPSavedEstimateKey];
  }
}

/// The estimate of the last session if it is recent and of a network of the same kind, else 0.
+ (double)savedEstimateForNetworkKind:(FVPNetworkKind)kind {
  NSArray *saved = [NSUserDefaults.standardUserDefaults arrayForKey:FVPSavedEstimateKey];
  if (saved.count != 3 || [saved[1] integerValue] != kind) {
    return 0;
  }
  NSTimeInterval age = -[(NSDate *)saved[2] timeIntervalSinceNow];
  return age >= 0 && age < FVPSavedEstimateMaxAge ? [saved[0] doubleValue] : 0;
}

- (void)startNetworkMonitoring {
  _pathMonitor = nw_path_monitor_create();
  nw_path_monitor_set_queue(_pathMonitor, dispatch_get_global_queue(QOS_CLASS_UTILITY, 0));
  __weak typeof(self) weakSelf = self;
  nw_path_monitor_set_update_handler(_pathMonitor, ^(nw_path_t path) {
    typeof(self) strongSelf = weakSelf;
    if (strongSelf == nil) {
      return;
    }
    FVPNetworkKind kind;
    if (nw_path_get_status(path) != nw_path_status_satisfied) {
      kind = FVPNetworkKindUnknown;
    } else if (nw_path_is_constrained(path)) {
      kind = FVPNetworkKindConstrained;
    } else if (nw_path_is_expensive(path)) {
      kind = FVPNetworkKindExpensive;
    } else {
      kind = FVPNetworkKindUnconstrained;
    }
    os_unfair_lock_lock(&strongSelf->_networkLock);
    BOOL changed = strongSelf->_networkKind != kind;
    strongSelf->_networkKind = kind;
    // Throughput measured on the previous network says nothing about the new one.
    if (changed) {
      strongSelf->_estimatedBitsPerSecond =
          strongSelf->_isFirstNetwork
              ? [FVPVideoPlayerCacheManager savedEstimateForNetworkKind:kind]
              : 0;
      strongSelf->_isFirstNetwork = NO;
      // A saved estimate comes from a whole session.
      strongSelf->_sampleCount =
          strongSelf->_estimatedBitsPerSecond > 0 ? FVPMinSamplesOfSlowConnection : 0;
    }
    os_unfair_lock_unlock(&strongSelf->_networkLock);
    // Cellular paths report updates every few seconds without a change of kind.
    if (changed) {
      os_log_debug(FVPVideoPipelineLog(), "net kind=%ld", (long)kind);
    }
  });
  nw_path_monitor_start(_pathMonitor);
}

/// Removes assets cached under an older variant policy (see FVPVariantPolicyVersion). Runs off
/// the main thread: SJMediaCacheServer creates and removes assets under the same lock, so a
/// player created meanwhile waits for the purge instead of losing its files mid-playback.
- (void)purgeCacheFromOlderVariantPolicyIfNeeded {
  NSUserDefaults *defaults = NSUserDefaults.standardUserDefaults;
  if ([defaults integerForKey:FVPVariantPolicyVersionKey] >= FVPVariantPolicyVersion) {
    return;
  }
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
    [SJMediaCacheServer.shared removeAllCaches];
    // Marked done only after the purge, so an app killed mid-purge retries on the next launch.
    [defaults setInteger:FVPVariantPolicyVersion forKey:FVPVariantPolicyVersionKey];
    os_log_debug(FVPVideoPipelineLog(), "purged cache for variant policy %ld",
                 (long)FVPVariantPolicyVersion);
  });
}

#pragma mark - Low start

/// Called as a video gets its own quality, `selected`, which it then keeps for as long as it is
/// cached. One that got it on a fast connection has a first segment by then, or gets it soon.
- (void)rememberLowQualityOf:(NSArray<id<HLSVariantStream>> *)streams
                       below:(id<HLSVariantStream>)selected
                     ofVideo:(NSURL *)url
                          at:(NSURL *)masterURL {
  if (![self isConnectionSlow]) {
    return;
  }
  id<HLSVariantStream> lowest = selected;
  for (id<HLSVariantStream> stream in streams) {
    if (stream.bandwidth < lowest.bandwidth) {
      lowest = stream;
    }
  }
  if (lowest.URI != nil &&
      lowest.bandwidth < (double)selected.bandwidth * FVPMaxShareOfLowQuality) {
    [self.lowPlaylists setObject:[NSURL URLWithString:lowest.URI relativeToURL:masterURL].absoluteURL
                          forKey:url.absoluteString];
  }
}

- (nullable FVPLowStart *)lowStartForURL:(NSURL *)url resolvedURL:(NSURL *)resolvedURL {
  if ([resolvedURL isEqual:url] || ![url.pathExtension isEqualToString:@"m3u8"] ||
      ![self isConnectionSlow]) {
    return nil;
  }
  return [[FVPLowStart alloc]
      initWithVideoURL:url
           resolvedURL:resolvedURL
                loader:^(void (^completion)(NSString *_Nullable)) {
                  [self loadLowStartOfURL:url
                               completion:^(NSString *playlist, NSURL *lowPlaylistURL) {
                                 completion(playlist);
                               }];
                }];
}

/// Loads the playlists of `url` through the cache server, which keeps them, and makes the one of its
/// low start. Answers with nil if it has none.
- (void)loadLowStartOfURL:(NSURL *)url
               completion:(void (^)(NSString *_Nullable playlist,
                                    NSURL *_Nullable lowPlaylistURL))completion {
  [self.videosStartingLow setObject:@YES forKey:url.absoluteString];
  NSURL *masterURL = [SJMediaCacheServer.shared proxyURLFromURL:url];
  [self loadTextAtURL:masterURL
           completion:^(NSString *master) {
             // Known since the server chose the video's own quality, for this answer at the latest.
             NSURL *lowPlaylistURL = [self.lowPlaylists objectForKey:url.absoluteString];
             NSURL *ownURL = [FVPLowStart qualityPlaylistURLInMasterPlaylist:master ?: @""
                                                                       atURL:masterURL];
             if (lowPlaylistURL == nil || ownURL == nil) {
               completion(nil, nil);
               return;
             }
             NSURL *lowURL = [SJMediaCacheServer.shared proxyURLFromURL:lowPlaylistURL];
             __block NSString *lowText;
             __block NSString *ownText;
             dispatch_group_t loading = dispatch_group_create();
             dispatch_group_enter(loading);
             [self loadTextAtURL:lowURL
                      completion:^(NSString *text) {
                        lowText = text;
                        dispatch_group_leave(loading);
                      }];
             dispatch_group_enter(loading);
             [self loadTextAtURL:ownURL
                      completion:^(NSString *text) {
                        ownText = text;
                        dispatch_group_leave(loading);
                      }];
             dispatch_group_notify(
                 loading, dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
                   NSString *playlist = [FVPLowStart playlistWithLowPlaylist:lowText ?: @""
                                                                       atURL:lowURL
                                                                    playlist:ownText ?: @""
                                                                       atURL:ownURL];
                   os_log_debug(FVPVideoPipelineLog(), "low start file=%{public}@ low=%{public}@ ok=%d",
                                url.lastPathComponent, lowPlaylistURL.lastPathComponent,
                                playlist != nil);
                   completion(playlist, playlist != nil ? lowPlaylistURL : nil);
                 });
           }];
}

- (void)loadTextAtURL:(NSURL *)url completion:(void (^)(NSString *_Nullable text))completion {
  static NSURLSession *session;
  static dispatch_once_t onceToken;
  dispatch_once(&onceToken, ^{
    // The answers are stored by the cache server.
    session = [NSURLSession
        sessionWithConfiguration:NSURLSessionConfiguration.ephemeralSessionConfiguration];
  });
  [[session dataTaskWithURL:url
          completionHandler:^(NSData *data, NSURLResponse *response, NSError *error) {
            completion(error == nil ? [[NSString alloc] initWithData:data
                                                            encoding:NSUTF8StringEncoding]
                                    : nil);
          }] resume];
}

#pragma mark - Cache

- (void)setEnableCache:(BOOL)enableCache
         cacheDirectory:(NSString *)cacheDirectory
          maxCacheBytes:(int64_t)maxCacheBytes
           maxFileBytes:(int64_t)maxFileBytes {
  self.videoPlayerOptions.enableCache = enableCache;
  self.videoPlayerOptions.cacheDirectory = cacheDirectory;
  self.videoPlayerOptions.maxCacheBytes = maxCacheBytes;
  self.videoPlayerOptions.maxFileBytes = maxFileBytes;
  dispatch_async(FVPVideoPlayerCacheManager.cacheServerStartQueue, ^{
    SJMediaCacheServer.shared.cacheMaxDiskSize = maxCacheBytes;
  });
}

- (NSURL *)resolvedURLForURL:(NSURL *)url {
  // The player goes on from the bytes a stopped preload stored. Beside one that still runs, it
  // would load the same segment a second time, from the start.
  [self cancelPreloadForURL:url.absoluteString];
  NSURL *resolvedURL = url;
  BOOL cacheable = self.videoPlayerOptions.enableCache && FVPURLIsCacheableRemoteResource(url);
  if (cacheable && !atomic_load(&_cacheServerRunning)) {
    // proxyURLFromURL: would start the server on this (main) thread.
    [self startCacheServerIfNeeded];
  } else if (cacheable) {
    NSURL *proxyURL = [SJMediaCacheServer.shared proxyURLFromURL:url];
    if (proxyURL) {
      resolvedURL = proxyURL;
      [self beginFirstSegmentOfNewVideo:url];
    }
  }
  if (os_log_type_enabled(FVPVideoPipelineLog(), OS_LOG_TYPE_DEBUG)) {
    // isFullyStoredAssetForURL: reads the asset's cache state, so only ask while debugging.
    BOOL stored = cacheable && [SJMediaCacheServer.shared isFullyStoredAssetForURL:url];
    os_log_debug(FVPVideoPipelineLog(), "resolve cache=%d stored=%d file=%{public}@", cacheable,
                 stored, url.lastPathComponent);
  }
  return resolvedURL;
}

/// AVPlayer makes its first request about 30 ms after it was made, and one for a segment after two
/// answers. If the playlists of `url` were kept, that segment is known now.
- (void)beginFirstSegmentOfNewVideo:(NSURL *)url {
  NSURL *segment = [self.firstSegments objectForKey:url];
  // On a slow connection the video may start in its lowest quality.
  if (segment == nil || [self isConnectionSlow]) {
    return;
  }
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
    // The server has a folder for each video that it loaded before, and the segment in it.
    NSString *path =
        [MCSRootDirectory assetPathForFilename:[MCSURL.shared assetNameForURL:url]];
    if (![NSFileManager.defaultManager fileExistsAtPath:path]) {
      [self beginFirstSegment:segment];
    }
  });
}

+ (NSURL *)internetURLForResolvedURL:(NSURL *)url {
  return [MCSURL.shared restoreURLFromProxyURL:url];
}

// Warms the shared SJMediaCacheServer disk cache for `uri` without creating an AVPlayerItem or
// allocating a decoder: prefetch writes into the exact same cache resolvedURLForURL: reads from
// (same original URL, same proxy/cache-key resolution), so a subsequent player is a cache hit.
- (void)preloadURL:(NSString *)uri
       segmentCount:(NSInteger)segmentCount
        httpHeaders:(NSDictionary<NSString *, NSString *> *)httpHeaders
          startsLow:(BOOL)startsLow
         completion:(void (^)(NSError *_Nullable))completion {
  NSURL *assetURL = [NSURL URLWithString:uri];
  if (!self.videoPlayerOptions.enableCache || !FVPURLIsCacheableRemoteResource(assetURL)) {
    completion(nil);
    return;
  }
  if (!atomic_load(&_cacheServerRunning)) {
    // A prefetch would start the server on this (main) thread.
    [self startCacheServerIfNeeded];
    completion(nil);
    return;
  }

  if (segmentCount == 0) {
    // Nothing of it is stored yet.
    [self keepPlaylistsOfVideo:assetURL];
    completion(nil);
    return;
  }

  for (NSString *field in httpHeaders) {
    [SJMediaCacheServer.shared setHTTPHeaderField:field
                                         withValue:httpHeaders[field]
                                       forAssetURL:assetURL
                                            ofType:MCSDataTypeHLS];
  }

  FVPCancelPrefetchTask(self.prefetchTasksByURL[uri]);
  if (!startsLow || httpHeaders.count > 0 || ![assetURL.pathExtension isEqualToString:@"m3u8"] ||
      ![self isConnectionSlow]) {
    [self prefetchURL:assetURL forPreloadOf:uri segmentCount:segmentCount completion:completion];
    return;
  }
  // Stands for the prefetch, and is canceled in its place, until the playlists say what to fetch.
  id<MCSPrefetchTask> pending = (id)[[NSOperation alloc] init];
  self.prefetchTasksByURL[uri] = pending;
  [self.waitingLowPreloads addObject:^(FVPVideoPlayerCacheManager *manager,
                                       dispatch_block_t done) {
    void (^finish)(NSError *) = ^(NSError *error) {
      completion(error);
      done();
    };
    NSError *canceled = [NSError errorWithDomain:NSCocoaErrorDomain
                                            code:NSUserCancelledError
                                        userInfo:nil];
    if (manager.prefetchTasksByURL[uri] != pending) {
      finish(canceled);
      return;
    }
    [manager loadLowStartOfURL:assetURL
                    completion:^(NSString *playlist, NSURL *lowPlaylistURL) {
                      dispatch_async(dispatch_get_main_queue(), ^{
                        if (manager.prefetchTasksByURL[uri] != pending) {
                          finish(canceled);
                          return;
                        }
                        [manager prefetchURL:lowPlaylistURL ?: assetURL
                                forPreloadOf:uri
                                segmentCount:lowPlaylistURL != nil ? 1 : segmentCount
                                  completion:finish];
                        // Canceled before its turn, it ends without calling its completion.
                        [(NSOperation *)manager.prefetchTasksByURL[uri]
                            setCompletionBlock:^{
                              dispatch_async(dispatch_get_main_queue(), done);
                            }];
                      });
                    }];
  }];
  [self runWaitingLowPreloads];
}

- (void)runWaitingLowPreloads {
  while (self.waitingLowPreloads.count > 0 &&
         self.runningLowPreloadCount < FVPMaxConcurrentPrefetchCount) {
    void (^preload)(FVPVideoPlayerCacheManager *, dispatch_block_t) =
        self.waitingLowPreloads.firstObject;
    [self.waitingLowPreloads removeObjectAtIndex:0];
    self.runningLowPreloadCount++;
    __block BOOL isRunning = YES;
    preload(self, ^{
      if (!isRunning) {
        return;
      }
      isRunning = NO;
      self.runningLowPreloadCount--;
      [self runWaitingLowPreloads];
    });
  }
}

/// Fetches the first segments of `assetURL`, until `cancelPreloadForURL:` for `uri`.
- (void)prefetchURL:(NSURL *)assetURL
       forPreloadOf:(NSString *)uri
       segmentCount:(NSInteger)segmentCount
         completion:(void (^)(NSError *_Nullable))completion {
  __weak typeof(self) weakSelf = self;
  CFTimeInterval start = CACurrentMediaTime();
  NSString *file = assetURL.lastPathComponent;
  os_log_debug(FVPVideoPipelineLog(), "prefetch start file=%{public}@ segs=%ld", file,
               (long)segmentCount);
  // Weak: the task retains this completion block until it finishes. Read on the main queue only,
  // after the assignment below has run.
  __block __weak id<MCSPrefetchTask> weakTask = nil;
  id<MCSPrefetchTask> task = [SJMediaCacheServer.shared
      prefetchWithURL:assetURL
      prefetchFileCount:(NSUInteger)MAX(segmentCount, 1)
             progress:nil
           completion:^(NSError *_Nullable prefetchError) {
             os_log_debug(FVPVideoPipelineLog(), "prefetch end file=%{public}@ ms=%.0f err=%ld",
                          file, (CACurrentMediaTime() - start) * 1000, (long)prefetchError.code);
             // SJMediaCacheServer completes on its own queue; the task map is only touched on
             // the main thread, where the plugin's preload and cancel calls arrive.
             dispatch_async(dispatch_get_main_queue(), ^{
               typeof(self) strongSelf = weakSelf;
               // A newer prefetch of the same URL may have replaced this one.
               if (strongSelf != nil && strongSelf.prefetchTasksByURL[uri] == weakTask) {
                 [strongSelf.prefetchTasksByURL removeObjectForKey:uri];
               }
               completion(prefetchError);
             });
           }];
  weakTask = task;
  if (task) {
    self.prefetchTasksByURL[uri] = task;
  } else {
    completion(nil);
  }
}

- (void)cancelPreloadForURL:(NSString *)uri {
  FVPCancelPrefetchTask(self.prefetchTasksByURL[uri]);
  [self.prefetchTasksByURL removeObjectForKey:uri];
}

@end
