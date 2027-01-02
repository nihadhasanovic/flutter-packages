//
//  FVPVideoPlayerCacheManager.h
//  video_player_avfoundation
//
//  Created by Imran Spahić on 27. 2. 2024..
//

#import <Foundation/Foundation.h>
#import <os/log.h>

@class FVPLowStart;

NS_ASSUME_NONNULL_BEGIN

/// Diagnostic log for the video pipeline (subsystem `video_player`, category `VPM`). Write only
/// debug-level entries: they are kept only while a log stream is attached (Console.app with
/// "Include Debug Messages", or `log stream --level debug --predicate 'category == "VPM"'`), so
/// they cost almost nothing otherwise.
os_log_t FVPVideoPipelineLog(void);

/// The kind of network the device currently uses, as far as variant selection cares.
typedef NS_ENUM(NSInteger, FVPNetworkKind) {
  FVPNetworkKindUnknown = 0,
  /// Wi-Fi or wired, not in Low Data Mode.
  FVPNetworkKindUnconstrained = 1,
  /// Cellular or a personal hotspot.
  FVPNetworkKindExpensive = 2,
  /// Low Data Mode is on.
  FVPNetworkKindConstrained = 3,
};

/// Encapsulates the plugin's SJMediaCacheServer-backed HTTP(S)/HLS proxy caching and
/// controller-less cache preload. Isolating the dependency to this Objective-C target means the
/// Swift plugin entry point never needs direct visibility into SJMediaCacheServer's module.
NS_SWIFT_NAME(VideoPlayerCacheManager)
@interface FVPVideoPlayerCacheManager : NSObject

- (instancetype)init NS_DESIGNATED_INITIALIZER;

/// Applies cache configuration from the plugin's setCacheOptions pigeon call.
- (void)setEnableCache:(BOOL)enableCache
         cacheDirectory:(NSString *)cacheDirectory
          maxCacheBytes:(int64_t)maxCacheBytes
           maxFileBytes:(int64_t)maxFileBytes NS_SWIFT_NAME(setEnableCache(_:cacheDirectory:maxCacheBytes:maxFileBytes:));

/// Returns the URL that should be used to build the AVURLAsset for `url`: the SJMediaCacheServer
/// local proxy URL when caching is enabled and `url` is a cacheable http(s) resource, otherwise
/// `url` unchanged.
- (NSURL *)resolvedURLForURL:(NSURL *)url NS_SWIFT_NAME(resolvedURL(for:));

/// What starts `url` in its lowest quality, for a `url` that `resolvedURLForURL:` turned into
/// `resolvedURL`. Nil if it starts as ever: the connection is fast or not measured yet, or it is no
/// HLS video from the cache server.
- (nullable FVPLowStart *)lowStartForURL:(NSURL *)url
                             resolvedURL:(NSURL *)resolvedURL
    NS_SWIFT_NAME(lowStart(for:resolvedURL:));

/// Returns the internet URL that `resolvedURLForURL:` turned into `url`, or `url` itself when it is
/// not one of the local proxy.
+ (NSURL *)internetURLForResolvedURL:(NSURL *)url;

/// The serial queue the local cache server is set up and started on, never the main thread. Exposed
/// for tests.
@property(class, nonatomic, readonly) dispatch_queue_t cacheServerStartQueue;

/// Warms the shared disk cache for `uri` without creating an AVPlayerItem or allocating a
/// decoder. `completion` is invoked with a non-nil error only on failure. With a `segmentCount`
/// of 0 the video's playlists are kept in memory for its player, the CDN's edge fetches its first
/// segment, and nothing is stored. With `startsLow` it fetches what a player with a
/// `lowStartForURL:` begins with, if there is one now.
- (void)preloadURL:(NSString *)uri
       segmentCount:(NSInteger)segmentCount
        httpHeaders:(NSDictionary<NSString *, NSString *> *)httpHeaders
          startsLow:(BOOL)startsLow
         completion:(void (^)(NSError *_Nullable))completion
    NS_SWIFT_NAME(preloadURL(_:segmentCount:httpHeaders:startsLow:completion:));

- (void)cancelPreloadForURL:(NSString *)uri NS_SWIFT_NAME(cancelPreload(forURL:));

/// Whether the estimated throughput is so low that a video starts in its lowest quality. NO while
/// unknown.
@property(nonatomic, readonly) BOOL isConnectionSlow;

/// The estimated throughput in bits per second, 0 while unknown. Exposed for tests.
@property(nonatomic, readonly) double estimatedBitsPerSecond;

/// Adds one measured download to the estimate. Exposed for tests.
- (void)addThroughputSampleBitsPerSecond:(double)sample NS_SWIFT_NAME(addThroughputSample(_:));

/// The estimate of the last session if it is recent and of a network of the same kind, else 0.
+ (double)savedEstimateForNetworkKind:(FVPNetworkKind)kind
    NS_SWIFT_NAME(savedEstimate(for:));

/// Index of the HLS variant to proxy and cache, given each variant's peak `BANDWIDTH` and
/// `AVERAGE-BANDWIDTH` (0 when absent) in playlist order. Picks the highest variant whose
/// average bandwidth fits 60% of the estimate; the highest variant while nothing is measured
/// yet; the lowest variant in Low Data Mode or when nothing fits.
+ (NSInteger)indexOfPreferredVariantWithBandwidths:(NSArray<NSNumber *> *)bandwidths
                                 averageBandwidths:(NSArray<NSNumber *> *)averageBandwidths
                            estimatedBitsPerSecond:(double)estimatedBitsPerSecond
                                       networkKind:(FVPNetworkKind)networkKind;

@end

NS_ASSUME_NONNULL_END
