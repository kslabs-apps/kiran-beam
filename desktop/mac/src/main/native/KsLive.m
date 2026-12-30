#import "KsLive.h"
#import <ScreenCaptureKit/ScreenCaptureKit.h>
#import <VideoToolbox/VideoToolbox.h>
#import <os/lock.h>
#import <stdatomic.h>

static const int kBitsPerSecond = 8000000;
static const int kFramesPerSecond = 60;
static const double kMaxWidth = 1920, kMaxHeight = 1080, kMinSide = 64;
static const int kMaxInEncoder = 3; // more waiting than this only adds delay

// ---- Sizes ------------------------------------------------------------------------------------------

static double even(double v) { return MAX(kMinSide, 2 * floor((v + 0.01) / 2)); }

CGSize KsFit(CGSize points, double scale) {
    double w = points.width * scale, h = points.height * scale;
    if (!(w > 0) || !(h > 0) || !isfinite(w) || !isfinite(h)) return CGSizeMake(kMinSide, kMinSide);
    double f = MIN(1, MIN(kMaxWidth / w, kMaxHeight / h));
    return CGSizeMake(even(w * f), even(h * f));
}

static BOOL KsValidArea(CGRect a) {
    return isfinite(a.origin.x) && isfinite(a.origin.y) && isfinite(a.size.width) && isfinite(a.size.height) &&
        a.size.width > 0 && a.size.height > 0;
}

CGRect KsClamp(CGRect a, CGSize display, double scale) {
    if (!KsValidArea(a) || !(display.width > 0) || !(display.height > 0) ||
        !isfinite(display.width) || !isfinite(display.height) || !(scale > 0) || !isfinite(scale)) {
        return CGRectNull;
    }
    double least = kMinSide / scale;
    double w = MIN(display.width, MAX(least, round(a.size.width * scale) / scale));
    double h = MIN(display.height, MAX(least, round(a.size.height * scale) / scale));
    double x = round(a.origin.x * scale) / scale, y = round(a.origin.y * scale) / scale;
    return CGRectMake(MIN(MAX(x, 0), display.width - w), MIN(MAX(y, 0), display.height - h), w, h);
}

static double displayScale(CGDirectDisplayID display) {
    CGDisplayModeRef mode = CGDisplayCopyDisplayMode(display);
    if (!mode) return 1;
    size_t points = CGDisplayModeGetWidth(mode), pixels = CGDisplayModeGetPixelWidth(mode);
    CGDisplayModeRelease(mode);
    return points > 0 && pixels > points ? (double)pixels / points : 1;
}

static int64_t nowUs(void) { return CMTimeConvertScale(CMClockGetTime(CMClockGetHostTimeClock()), 1000000, kCMTimeRoundingMethod_Default).value; }

/// Where a window is, in points; false when it no longer exists. Needs no permission.
static BOOL windowBounds(CGWindowID window, CGRect *bounds) {
    NSArray *found = CFBridgingRelease(CGWindowListCopyWindowInfo(kCGWindowListOptionIncludingWindow, window));
    NSDictionary *info = found.firstObject;
    return info && CGRectMakeWithDictionaryRepresentation((__bridge CFDictionaryRef)info[(id)kCGWindowBounds], bounds);
}

static BOOL ownWindowShown(void) {
    NSArray *shown = CFBridgingRelease(CGWindowListCopyWindowInfo(kCGWindowListOptionOnScreenOnly, kCGNullWindowID));
    for (NSDictionary *w in shown) if ([w[(id)kCGWindowOwnerPID] intValue] == getpid()) return YES;
    return NO;
}

// ---- One session --------------------------------------------------------------------------------------

@interface KsSession () <SCStreamOutput, SCStreamDelegate>
@end

static os_unfair_lock sessionsLock = OS_UNFAIR_LOCK_INIT;
static NSMutableDictionary<NSNumber *, KsSession *> *sessions;

@implementation KsSession {
    int64_t _number;
    KsWhat _what;
    uint32_t _target; // window or display
    CGRect _area;     // Part: the rectangle asked for, points from the display's top left corner
    KsFormatCallback _format;
    KsFrameCallback _frame;
    KsEndCallback _end;
    dispatch_queue_t _queue;
    BOOL _over;
    _Atomic BOOL _stopping;

    // Capture
    SCStream *_stream;
    dispatch_source_t _watch;
    id _screen; // the added display: it exists as long as this does
    CGRect _source;
    CGSize _size;
    double _windowScale;
    BOOL _updating, _leftOut, _apart;

    // Encoder
    VTCompressionSessionRef _encoder;
    uint64_t _encoderGen;
    size_t _width, _height;
    int32_t _bitsPerSecond; // what the next encoder starts with: the last rate the running one took
    CVPixelBufferRef _last;
    int64_t _lastPts;
    int _inEncoder, _failures;
    BOOL _wantKey, _keyInEncoder, _again;
    // Used only by the encoder's own callback, which runs one at a time.
    NSData *_sps, *_pps;
    NSMutableData *_bytes;
}

+ (instancetype)startWithNumber:(int64_t)number what:(KsWhat)what target:(int64_t)target area:(CGRect)area
                         format:(KsFormatCallback)format frame:(KsFrameCallback)frame end:(KsEndCallback)end {
    KsSession *s = [KsSession new];
    s->_number = number;
    s->_what = what;
    s->_target = (uint32_t)target;
    s->_area = area;
    s->_format = format;
    s->_frame = frame;
    s->_end = end;
    s->_wantKey = YES;
    s->_bitsPerSecond = kBitsPerSecond;
    s->_bytes = [NSMutableData new];
    s->_queue = dispatch_queue_create("com.ks.beam.live",
        dispatch_queue_attr_make_with_qos_class(DISPATCH_QUEUE_SERIAL_WITH_AUTORELEASE_POOL, QOS_CLASS_USER_INTERACTIVE, 0));
    os_unfair_lock_lock(&sessionsLock);
    if (!sessions) sessions = [NSMutableDictionary new];
    sessions[@(number)] = s;
    os_unfair_lock_unlock(&sessionsLock);
    if (what != KsWhatPushed) dispatch_async(s->_queue, ^{ [s begin]; });
    return s;
}

+ (instancetype)numbered:(int64_t)number {
    os_unfair_lock_lock(&sessionsLock);
    KsSession *s = sessions[@(number)];
    os_unfair_lock_unlock(&sessionsLock);
    return s;
}

- (void)dealloc {
    if (_last) CVPixelBufferRelease(_last);
    if (_encoder) { VTCompressionSessionInvalidate(_encoder); CFRelease(_encoder); }
}

- (void)finish:(KsEnd)reason {
    atomic_store(&_stopping, YES);
    dispatch_async(_queue, ^{ [self over:reason]; });
}

/// Ends once: no picture after this, the added screen gone, then the reason.
- (void)over:(KsEnd)reason {
    atomic_store(&_stopping, YES);
    if (_over) return;
    _over = YES;
    if (_watch) dispatch_source_cancel(_watch);
    _watch = nil;
    [_stream stopCaptureWithCompletionHandler:^(NSError *e) {}];
    _stream = nil;
    _screen = nil; // macOS moves its windows back
    [self closeEncoder];
    if (_last) CVPixelBufferRelease(_last);
    _last = NULL;
    os_unfair_lock_lock(&sessionsLock);
    [sessions removeObjectForKey:@(_number)];
    os_unfair_lock_unlock(&sessionsLock);
    _end(_number, reason);
}

// ---- Capture

- (void)begin {
    if (_over) return;
    CGMainDisplayID(); // ScreenCaptureKit needs a connection to the window server
    // Asking ScreenCaptureKit without the permission would open macOS's question: only askPermission() may.
    if (!CGPreflightScreenCaptureAccess()) return [self over:KsEndNoPermission];
    if (_what == KsWhatSecondScreen) {
        __weak KsSession *me = self;
        CGDirectDisplayID display = kCGNullDirectDisplay;
        _screen = KsVirtualScreenCreate(&display, _queue, ^{ [me finish:KsEndFailed]; });
        if (!_screen) return [self over:KsEndFailed];
        _target = display;
    }
    [self findTarget:30];
}

/// An added screen is not in macOS's list at once: asked again, up to `tries` times, 100 ms apart.
- (void)findTarget:(int)tries {
    [SCShareableContent getShareableContentExcludingDesktopWindows:NO onScreenWindowsOnly:NO
                                                 completionHandler:^(SCShareableContent *content, NSError *error) {
        dispatch_async(self->_queue, ^{
            if (self->_over) return;
            if (error) return [self failed:error];
            SCContentFilter *filter = [self filterFrom:content];
            if (filter) return [self capture:filter];
            if (self->_what == KsWhatWindow) return [self over:KsEndWindowClosed];
            if (self->_what != KsWhatSecondScreen || tries <= 1) return [self over:KsEndFailed];
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 100 * NSEC_PER_MSEC), self->_queue, ^{
                if (!self->_over) [self findTarget:tries - 1];
            });
        });
    }];
}

- (SCContentFilter *)filterFrom:(SCShareableContent *)content {
    if (_what == KsWhatWindow) {
        for (SCWindow *w in content.windows) if (w.windowID == _target) {
            SCContentFilter *f = [[SCContentFilter alloc] initWithDesktopIndependentWindow:w];
            _windowScale = MAX(1, f.pointPixelScale);
            return f;
        }
        return nil;
    }
    for (SCDisplay *d in content.displays) if (d.displayID == _target) {
        // On the added screen the owner may work in Kiran Beam too, so nothing is left out there.
        if (_what != KsWhatSecondScreen) for (SCRunningApplication *a in content.applications) if (a.processID == getpid()) {
            _leftOut = YES;
            return [[SCContentFilter alloc] initWithDisplay:d excludingApplications:@[ a ] exceptingWindows:@[]];
        }
        return [[SCContentFilter alloc] initWithDisplay:d excludingWindows:@[]];
    }
    return nil;
}

/// What part to read and the size to make it, from where things are now. False: the window or display is gone.
- (BOOL)measure:(CGRect *)source size:(CGSize *)size {
    CGRect b;
    if (_what == KsWhatWindow) {
        if (!windowBounds(_target, &b)) return NO;
        *source = CGRectNull;
        *size = KsFit(b.size, _windowScale);
        return YES;
    }
    b = CGDisplayBounds(_target);
    if (CGRectIsEmpty(b)) return NO;
    double scale = displayScale(_target);
    if (_what == KsWhatPart) {
        if (!KsValidArea(_area)) return NO;
        CGRect clamped = KsClamp(_area, b.size, scale);
        if (CGRectIsNull(clamped) || CGRectIsEmpty(clamped)) return NO;
        *source = clamped;
        *size = KsFit(clamped.size, scale);
    } else {
        *source = CGRectNull;
        *size = KsFit(b.size, scale);
    }
    return YES;
}

- (SCStreamConfiguration *)configuration {
    SCStreamConfiguration *c = [SCStreamConfiguration new];
    c.width = (size_t)_size.width;
    c.height = (size_t)_size.height;
    if (!CGRectIsNull(_source)) c.sourceRect = _source;
    c.minimumFrameInterval = CMTimeMake(1, kFramesPerSecond);
    c.queueDepth = 6; // the encoder holds up to three, we keep the last one
    c.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange;
    c.colorMatrix = kCGDisplayStreamYCbCrMatrix_ITU_R_709_2;
    c.colorSpaceName = kCGColorSpaceITUR_709;
    c.scalesToFit = YES;
    c.showsCursor = YES;
    c.ignoreShadowsSingleWindow = YES;
    return c;
}

/// Ensures a newly created virtual display is not mirrored to the primary display before capture starts.
- (BOOL)ensureUnmirrored {
    if (_what != KsWhatSecondScreen) return YES;
    if (!CGDisplayIsInMirrorSet(_target)) {
        _apart = YES;
        return YES;
    }
    CGDisplayConfigRef change;
    if (CGBeginDisplayConfiguration(&change) != kCGErrorSuccess) return NO;
    CGError cfgErr = CGConfigureDisplayMirrorOfDisplay(change, _target, kCGNullDirectDisplay);
    CGError doneErr = cfgErr == kCGErrorSuccess ? CGCompleteDisplayConfiguration(change, kCGConfigureForSession) : cfgErr;
    if (doneErr == kCGErrorSuccess && !CGDisplayIsInMirrorSet(_target)) {
        _apart = YES;
        return YES;
    }
    if (cfgErr != kCGErrorSuccess) CGCancelDisplayConfiguration(change);
    return NO;
}

- (void)capture:(SCContentFilter *)filter {
    if (![self measure:&_source size:&_size]) return [self over:_what == KsWhatWindow ? KsEndWindowClosed : KsEndFailed];
    if (_what == KsWhatSecondScreen) [self ensureUnmirrored];
    _stream = [[SCStream alloc] initWithFilter:filter configuration:[self configuration] delegate:self];
    NSError *error = nil;
    if (![_stream addStreamOutput:self type:SCStreamOutputTypeScreen sampleHandlerQueue:_queue error:&error]) return [self failed:error];
    [_stream startCaptureWithCompletionHandler:^(NSError *e) {
        if (e) dispatch_async(self->_queue, ^{ [self failed:e]; });
    }];
    // Twice a second: closed? resized? Very little work, and nothing is sent.
    __weak KsSession *me = self;
    _watch = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, _queue);
    dispatch_source_set_timer(_watch, dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC / 2), NSEC_PER_SEC / 2, NSEC_PER_SEC / 10);
    dispatch_source_set_event_handler(_watch, ^{ [me follow]; });
    dispatch_resume(_watch);
}

- (void)follow {
    if (_over || !_stream) return;
    CGRect source;
    CGSize size;
    if (![self measure:&source size:&size]) return [self over:_what == KsWhatWindow ? KsEndWindowClosed : KsEndFailed];
    BOOL sameSource = CGRectIsNull(source) ? CGRectIsNull(_source) : CGRectEqualToRect(source, _source);
    if (!_updating && !(sameSource && CGSizeEqualToSize(size, _size))) {
        _source = source;
        _size = size;
        _updating = YES; // one change at a time; the newest place is read again after it
        [_stream updateConfiguration:[self configuration] completionHandler:^(NSError *e) {
            dispatch_async(self->_queue, ^{
                self->_updating = NO;
                if (e) {
                    // Reset so the next tick retries instead of sticking on the old rectangle.
                    self->_source = CGRectNull;
                    self->_size = CGSizeZero;
                } else {
                    [self follow];
                }
            });
        }];
    }
    // macOS may mirror the virtual display at any time; unmirror whenever it is in a mirror set.
    if (_what == KsWhatSecondScreen && CGDisplayIsInMirrorSet(_target)) {
        _apart = NO;
        [self ensureUnmirrored];
    }
    // Kiran Beam had no window when the capture began, and has one now: leave it out too.
    if ((_what == KsWhatWhole || _what == KsWhatPart) && !_leftOut && ownWindowShown()) {
        _leftOut = YES;
        [SCShareableContent getShareableContentExcludingDesktopWindows:NO onScreenWindowsOnly:NO
                                                     completionHandler:^(SCShareableContent *content, NSError *error) {
            dispatch_async(self->_queue, ^{
                if (self->_over) return;
                self->_leftOut = NO;
                SCContentFilter *f = content ? [self filterFrom:content] : nil;
                if (f && self->_leftOut) [self->_stream updateContentFilter:f completionHandler:^(NSError *e) {}];
            });
        }];
    }
}

- (void)move:(CGRect)area {
    dispatch_async(_queue, ^{
        if (self->_what != KsWhatPart) return;
        self->_area = area;
        [self follow];
    });
}

- (void)failed:(NSError *)error {
    if (_over) return;
    CGRect b;
    BOOL ours = [error.domain isEqualToString:SCStreamErrorDomain];
    NSLog(@"Kiran Beam: capture ended: %@ %ld", error.domain, (long)error.code);
    [self over:_what == KsWhatWindow && !windowBounds(_target, &b) ? KsEndWindowClosed
        : ours && error.code == SCStreamErrorUserDeclined ? KsEndNoPermission
        : ours && error.code == SCStreamErrorUserStopped ? KsEndStopped
        : KsEndFailed];
}

- (void)stream:(SCStream *)stream didStopWithError:(NSError *)error {
    dispatch_async(_queue, ^{ [self failed:error]; });
}

- (void)stream:(SCStream *)stream didOutputSampleBuffer:(CMSampleBufferRef)sample ofType:(SCStreamOutputType)type {
    if (_over || atomic_load(&_stopping) || type != SCStreamOutputTypeScreen) return;
    // Never stream the main display while the virtual display is still mirrored.
    if (_what == KsWhatSecondScreen && (!_apart || CGDisplayIsInMirrorSet(_target))) return;
    NSArray *info = (__bridge NSArray *)CMSampleBufferGetSampleAttachmentsArray(sample, false);
    // Only a changed picture is "complete"; a still screen sends "idle" and we send nothing.
    if ([info.firstObject[SCStreamFrameInfoStatus] integerValue] != SCFrameStatusComplete) return;
    CVPixelBufferRef picture = CMSampleBufferGetImageBuffer(sample);
    CMTime pts = CMSampleBufferGetPresentationTimeStamp(sample);
    if (picture) [self take:picture ptsUs:CMTimeConvertScale(pts, 1000000, kCMTimeRoundingMethod_Default).value];
}

// ---- Encoder

- (void)push:(CVPixelBufferRef)picture ptsUs:(int64_t)ptsUs {
    CVPixelBufferRetain(picture);
    dispatch_async(_queue, ^{
        [self take:picture ptsUs:ptsUs];
        CVPixelBufferRelease(picture);
    });
}

- (void)requestKeyframe {
    dispatch_async(_queue, ^{
        if (self->_over || self->_keyInEncoder) return; // asked again before the answer: one is enough
        self->_wantKey = YES;
        if (self->_last) [self encode:nowUs()]; // also while the picture is still
    });
}

/// Changes the running encoder: no new one, no keyframe. One that refuses keeps its rate.
- (void)setBitrate:(int32_t)bitsPerSecond {
    dispatch_async(_queue, ^{
        if (self->_over || bitsPerSecond <= 0) return;
        if (self->_encoder) {
            OSStatus s = VTSessionSetProperty(self->_encoder, kVTCompressionPropertyKey_AverageBitRate,
                                              (__bridge CFNumberRef)@(bitsPerSecond));
            if (s != noErr) { NSLog(@"Kiran Beam: encoder rate %d: %d", bitsPerSecond, (int)s); return; }
        }
        self->_bitsPerSecond = bitsPerSecond;
    });
}

- (void)take:(CVPixelBufferRef)picture ptsUs:(int64_t)ptsUs {
    if (_over) return;
    CVPixelBufferRetain(picture);
    if (_last) CVPixelBufferRelease(_last);
    _last = picture;
    [self encode:ptsUs];
}

- (void)closeEncoder {
    _encoderGen++;
    _inEncoder = 0;
    _keyInEncoder = NO;
    if (!_encoder) return;
    VTCompressionSessionCompleteFrames(_encoder, kCMTimeInvalid);
    VTCompressionSessionInvalidate(_encoder);
    CFRelease(_encoder);
    _encoder = NULL;
}

- (BOOL)openEncoder:(size_t)width height:(size_t)height {
    [self closeEncoder];
    _encoderGen++;
    NSDictionary *hardware = @{
        (id)kVTVideoEncoderSpecification_RequireHardwareAcceleratedVideoEncoder: @YES,
        (id)kVTVideoEncoderSpecification_EnableLowLatencyRateControl: @YES, // one picture in, one out
    };
    if (VTCompressionSessionCreate(NULL, (int32_t)width, (int32_t)height, kCMVideoCodecType_H264, (__bridge CFDictionaryRef)hardware,
                                   NULL, NULL, NULL, NULL, &_encoder) != noErr) { _encoder = NULL; return NO; }
    NSDictionary *settings = @{
        (id)kVTCompressionPropertyKey_RealTime: @YES,
        (id)kVTCompressionPropertyKey_AllowFrameReordering: @NO,
        (id)kVTCompressionPropertyKey_ProfileLevel: (id)kVTProfileLevel_H264_High_AutoLevel,
        (id)kVTCompressionPropertyKey_AverageBitRate: @(_bitsPerSecond),
        (id)kVTCompressionPropertyKey_ExpectedFrameRate: @(kFramesPerSecond),
        (id)kVTCompressionPropertyKey_MaxKeyFrameInterval: @(INT32_MAX), // only when asked for
        (id)kVTCompressionPropertyKey_ReferenceBufferCount: @1, // a TV that holds as many pictures as it may, holds one
        (id)kVTCompressionPropertyKey_ColorPrimaries: (id)kCVImageBufferColorPrimaries_ITU_R_709_2,
        (id)kVTCompressionPropertyKey_TransferFunction: (id)kCVImageBufferTransferFunction_ITU_R_709_2,
        (id)kVTCompressionPropertyKey_YCbCrMatrix: (id)kCVImageBufferYCbCrMatrix_ITU_R_709_2,
    };
    for (NSString *key in settings) {
        OSStatus s = VTSessionSetProperty(_encoder, (__bridge CFStringRef)key, (__bridge CFTypeRef)settings[key]);
        if (s != noErr) NSLog(@"Kiran Beam: encoder setting %@: %d", key, (int)s);
    }
    VTCompressionSessionPrepareToEncodeFrames(_encoder);
    _width = width;
    _height = height;
    _wantKey = YES;
    return YES;
}

/// Encodes the newest picture.
- (void)encode:(int64_t)ptsUs {
    if (_inEncoder >= kMaxInEncoder) { _again = YES; return; } // the newest one goes as soon as there is room
    size_t w = CVPixelBufferGetWidth(_last), h = CVPixelBufferGetHeight(_last);
    if ((!_encoder || w != _width || h != _height) && ![self openEncoder:w height:h]) return [self over:KsEndFailed];
    BOOL key = _wantKey;
    uint64_t gen = _encoderGen;
    int64_t pts = MAX(ptsUs, _lastPts + 1);
    _lastPts = pts;
    _wantKey = NO;
    _keyInEncoder |= key;
    _inEncoder++;
    NSDictionary *options = key ? @{ (id)kVTEncodeFrameOptionKey_ForceKeyFrame: @YES } : nil;
    OSStatus status = VTCompressionSessionEncodeFrameWithOutputHandler(_encoder, _last, CMTimeMake(pts, 1000000), kCMTimeInvalid,
        (__bridge CFDictionaryRef)options, NULL, ^(OSStatus s, VTEncodeInfoFlags flags, CMSampleBufferRef out) {
            BOOL sent = !atomic_load(&self->_stopping) && s == noErr && out && !(flags & kVTEncodeInfo_FrameDropped) && [self send:out];
            dispatch_async(self->_queue, ^{ [self encoded:sent key:key status:s gen:gen]; });
        });
    if (status != noErr) [self encoded:NO key:key status:status gen:gen];
}

- (void)encoded:(BOOL)sent key:(BOOL)key status:(OSStatus)status gen:(uint64_t)gen {
    if (_over || gen != _encoderGen) return;
    if (_inEncoder > 0) _inEncoder--;
    if (key) _keyInEncoder = NO;
    if (status != noErr) { // for example after sleep: start again with a new encoder
        NSLog(@"Kiran Beam: encoder: %d", (int)status);
        if (++_failures > 3) return [self over:KsEndFailed];
        [self closeEncoder];
    }
    if (sent) _failures = 0;
    if (!sent) { _again = YES; _wantKey |= key; } // a dropped picture may be the last one before a still screen
    if (_again && _last) {
        _again = NO;
        if (sent) [self encode:nowUs()];
        else dispatch_after(dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC / kFramesPerSecond), _queue, ^{
            if (!self->_over && self->_inEncoder == 0) [self encode:nowUs()];
        });
    }
}

/// Encoder thread: one picture as Annex B, with the SPS and PPS in front of every keyframe.
- (BOOL)send:(CMSampleBufferRef)sample {
    if (atomic_load(&_stopping)) return NO;
    static const uint8_t start[4] = { 0, 0, 0, 1 };
    CMBlockBufferRef block = CMSampleBufferGetDataBuffer(sample);
    if (!block) return NO;
    size_t length = CMBlockBufferGetDataLength(block);
    NSArray *info = (__bridge NSArray *)CMSampleBufferGetSampleAttachmentsArray(sample, false);
    BOOL key = ![info.firstObject[(id)kCMSampleAttachmentKey_NotSync] boolValue];
    _bytes.length = 0;
    if (key) {
        CMFormatDescriptionRef f = CMSampleBufferGetFormatDescription(sample);
        const uint8_t *sps, *pps;
        size_t spsLength, ppsLength;
        if (CMVideoFormatDescriptionGetH264ParameterSetAtIndex(f, 0, &sps, &spsLength, NULL, NULL) != noErr ||
            CMVideoFormatDescriptionGetH264ParameterSetAtIndex(f, 1, &pps, &ppsLength, NULL, NULL) != noErr) return NO;
        NSData *newSps = [NSData dataWithBytes:sps length:spsLength], *newPps = [NSData dataWithBytes:pps length:ppsLength];
        if (![newSps isEqual:_sps] || ![newPps isEqual:_pps]) {
            _sps = newSps;
            _pps = newPps;
            CMVideoDimensions d = CMVideoFormatDescriptionGetDimensions(f);
            _format(_number, d.width, d.height, sps, (int32_t)spsLength, pps, (int32_t)ppsLength);
        }
        [_bytes appendBytes:start length:4];
        [_bytes appendData:newSps];
        [_bytes appendBytes:start length:4];
        [_bytes appendData:newPps];
    }
    size_t at = _bytes.length;
    _bytes.length = at + length;
    uint8_t *p = _bytes.mutableBytes;
    if (CMBlockBufferCopyDataBytes(block, 0, length, p + at) != noErr) return NO;
    // The encoder writes a 4-byte length before each part; Annex B wants a start code of the same size.
    for (size_t end = at + length; at + 4 <= end;) {
        size_t part = ((size_t)p[at] << 24) | ((size_t)p[at + 1] << 16) | ((size_t)p[at + 2] << 8) | p[at + 3];
        if (part > end - at - 4) return NO;
        memcpy(p + at, start, 4);
        at += 4 + part;
    }
    int64_t pts = CMTimeConvertScale(CMSampleBufferGetPresentationTimeStamp(sample), 1000000, kCMTimeRoundingMethod_Default).value;
    _frame(_number, p, (int32_t)_bytes.length, pts, key);
    return YES;
}

@end

// ---- For Kotlin -----------------------------------------------------------------------------------------

KS_API int32_t ks_live_permitted(void) { return CGPreflightScreenCaptureAccess(); }
KS_API void ks_live_ask_permission(void) { CGRequestScreenCaptureAccess(); }
KS_API int32_t ks_live_can_add_screen(void) { return KsVirtualScreenAvailable(@"CGVirtualDisplay"); }

KS_API int32_t ks_live_displays(int64_t *out, int32_t room) {
    CGDirectDisplayID ids[32];
    uint32_t count = 0;
    if (CGGetActiveDisplayList(32, ids, &count) != kCGErrorSuccess) return 0;
    int32_t n = MIN((int32_t)count, room);
    for (int32_t i = 0; i < n; i++) out[i] = ids[i];
    return n;
}

static NSString *oneLine(NSString *s) {
    return [[s ?: @"" componentsSeparatedByCharactersInSet:NSCharacterSet.controlCharacterSet] componentsJoinedByString:@" "];
}

/// One window per line: number, tab, app, tab, title. NULL without the permission. Free with ks_live_free.
KS_API char *ks_live_windows(void) {
    if (!CGPreflightScreenCaptureAccess()) return NULL;
    @autoreleasepool {
        CGMainDisplayID();
        dispatch_semaphore_t done = dispatch_semaphore_create(0);
        NSMutableArray<NSString *> *front = [NSMutableArray new], *back = [NSMutableArray new];
        [SCShareableContent getShareableContentExcludingDesktopWindows:YES onScreenWindowsOnly:NO
                                                     completionHandler:^(SCShareableContent *content, NSError *error) {
            for (SCWindow *w in content.windows) {
                SCRunningApplication *app = w.owningApplication;
                // Normal windows a person would name; not menus, badges, helpers or our own.
                if (w.windowLayer != 0 || !app || app.processID == getpid() || app.applicationName.length == 0) continue;
                if (w.frame.size.width < 100 || w.frame.size.height < 100 || (!w.onScreen && w.title.length == 0)) continue;
                [w.onScreen ? front : back addObject:[NSString stringWithFormat:@"%u\t%@\t%@", w.windowID, oneLine(app.applicationName), oneLine(w.title)]];
            }
            dispatch_semaphore_signal(done);
        }];
        if (dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 3 * NSEC_PER_SEC)) != 0) return NULL;
        const char *text = [[front arrayByAddingObjectsFromArray:back] componentsJoinedByString:@"\n"].UTF8String;
        return text ? strdup(text) : NULL;
    }
}

KS_API void ks_live_free(char *text) { free(text); }

KS_API void ks_live_start(int64_t session, int32_t what, int64_t target, double x, double y, double width, double height,
                          KsFormatCallback format, KsFrameCallback frame, KsEndCallback end) {
    [KsSession startWithNumber:session what:what target:target area:CGRectMake(x, y, width, height) format:format frame:frame end:end];
}
KS_API void ks_live_keyframe(int64_t session) { [[KsSession numbered:session] requestKeyframe]; }
KS_API void ks_live_bitrate(int64_t session, int32_t bitsPerSecond) { [[KsSession numbered:session] setBitrate:bitsPerSecond]; }
KS_API void ks_live_move(int64_t session, double x, double y, double width, double height) {
    [[KsSession numbered:session] move:CGRectMake(x, y, width, height)];
}
KS_API void ks_live_stop(int64_t session) { [[KsSession numbered:session] finish:KsEndStopped]; }
