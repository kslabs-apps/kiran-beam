// "Show on the TV", the Mac's side: ScreenCaptureKit in, H.264 out. C functions, called from
// MacScreenSource.kt through JNA. The Kotlin side picks the session numbers.
#pragma once
#import <CoreGraphics/CoreGraphics.h>
#import <CoreVideo/CoreVideo.h>
#import <Foundation/Foundation.h>

#define KS_API __attribute__((visibility("default")))

typedef NS_ENUM(int32_t, KsWhat) { KsWhatWindow = 0, KsWhatPart = 1, KsWhatWhole = 2, KsWhatSecondScreen = 3, KsWhatPushed = 4 };
typedef NS_ENUM(int32_t, KsEnd) { KsEndStopped = 0, KsEndWindowClosed = 1, KsEndNoPermission = 2, KsEndFailed = 3 };

typedef void (*KsFormatCallback)(int64_t session, int32_t width, int32_t height, const uint8_t *sps, int32_t spsLength,
                                 const uint8_t *pps, int32_t ppsLength);
typedef void (*KsFrameCallback)(int64_t session, const uint8_t *annexB, int32_t length, int64_t ptsUs, int32_t key);
typedef void (*KsEndCallback)(int64_t session, int32_t reason);

/// One picture on its way to the TV. All its state lives on its own serial queue.
@interface KsSession : NSObject
+ (instancetype)startWithNumber:(int64_t)number
                           what:(KsWhat)what
                         target:(int64_t)target
                           area:(CGRect)area
                         format:(KsFormatCallback)format
                          frame:(KsFrameCallback)frame
                            end:(KsEndCallback)end;
+ (instancetype)numbered:(int64_t)number;
/// A picture from the capture (or a test); encoded in order.
- (void)push:(CVPixelBufferRef)picture ptsUs:(int64_t)ptsUs;
- (void)requestKeyframe;
- (void)move:(CGRect)area;
- (void)finish:(KsEnd)reason;
@end

/// The size to encode: `points` at `scale`, made smaller to fit 1920 x 1080, never larger; even numbers.
CGSize KsFit(CGSize points, double scale);
/// `area` pushed inside a display of `display` points and laid on whole pixels.
CGRect KsClamp(CGRect area, CGSize display, double scale);

// KsVirtualScreen.m, the only place that knows the private CGVirtualDisplay.
/// Whether this macOS has the classes `<prefix>`, `<prefix>Descriptor`, ... with the methods we call.
BOOL KsVirtualScreenAvailable(NSString *prefix);
/// Adds a 1920 x 1080 screen at 60 Hz; nil when macOS refuses. It goes when the object is released.
id KsVirtualScreenCreate(CGDirectDisplayID *display, dispatch_queue_t queue, void (^gone)(void));
