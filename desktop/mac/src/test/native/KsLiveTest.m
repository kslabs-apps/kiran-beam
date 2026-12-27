// Only in the test build of the library: made-up pictures in, and a decoder that reads what came out.
#import "../../main/native/KsLive.h"
#import <ImageIO/ImageIO.h>
#import <VideoToolbox/VideoToolbox.h>
#import <mach/mach.h>

/// A grey page with sharp lines like text, and a bar that moves with `seed`; below zero: noise, the hardest picture. NV12.
static uint8_t luma(int x, int y, int seed, int width) {
    if (seed < 0) { uint32_t n = (uint32_t)(x * 374761393 + y * 668265263 + seed * 974634777); n = (n ^ (n >> 13)) * 1274126177u; return 16 + (n >> 24) % 220; }
    int bar = (seed * 8) % width;
    if (x >= bar && x < bar + 64) return 60;
    return (y % 20 < 10 && ((x / 3) * 7 + y / 20) % 5 < 2) ? 30 : 220;
}

KS_API void ks_test_push(int64_t session, int32_t width, int32_t height, int32_t seed, int64_t ptsUs) {
    @autoreleasepool {
        CVPixelBufferRef p = NULL;
        CVPixelBufferCreate(NULL, width, height, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                            (__bridge CFDictionaryRef)@{ (id)kCVPixelBufferIOSurfacePropertiesKey: @{} }, &p);
        CVPixelBufferLockBaseAddress(p, 0);
        uint8_t *y = CVPixelBufferGetBaseAddressOfPlane(p, 0), *c = CVPixelBufferGetBaseAddressOfPlane(p, 1);
        size_t rowY = CVPixelBufferGetBytesPerRowOfPlane(p, 0), rowC = CVPixelBufferGetBytesPerRowOfPlane(p, 1);
        for (int j = 0; j < height; j++) for (int i = 0; i < width; i++) y[j * rowY + i] = luma(i, j, seed, width);
        for (int j = 0; j < height / 2; j++) memset(c + j * rowC, 128, width);
        CVPixelBufferUnlockBaseAddress(p, 0);
        [[KsSession numbered:session] push:p ptsUs:ptsUs];
        CVPixelBufferRelease(p);
    }
}

// ---- Decoder: Annex B in, as the TV gets it ---------------------------------------------------------------

static VTDecompressionSessionRef decoder;
static CMVideoFormatDescriptionRef format;
static CVPixelBufferRef shown;

KS_API void ks_test_decode_reset(void) {
    if (decoder) { VTDecompressionSessionInvalidate(decoder); CFRelease(decoder); decoder = NULL; }
    if (format) { CFRelease(format); format = NULL; }
    if (shown) { CVPixelBufferRelease(shown); shown = NULL; }
}

/// Decodes one picture; 0, or what went wrong.
KS_API int32_t ks_test_decode(const uint8_t *b, int32_t length) {
    @autoreleasepool {
        if (length < 5 || memcmp(b, "\0\0\0\1", 4) != 0) return -1;
        NSMutableData *avcc = [NSMutableData new];
        NSData *sps, *pps;
        for (int at = 4; at < length;) {
            int end = at;
            while (end < length && !(end + 4 <= length && memcmp(b + end, "\0\0\0\1", 4) == 0)) end++;
            NSData *part = [NSData dataWithBytes:b + at length:end - at];
            int type = b[at] & 31;
            if (type == 7) sps = part;
            else if (type == 8) pps = part;
            else {
                uint32_t n = CFSwapInt32HostToBig((uint32_t)part.length);
                [avcc appendBytes:&n length:4];
                [avcc appendData:part];
            }
            at = end + 4;
        }
        if (sps && pps) {
            const uint8_t *sets[] = { sps.bytes, pps.bytes };
            size_t sizes[] = { sps.length, pps.length };
            CMVideoFormatDescriptionRef f = NULL;
            OSStatus s = CMVideoFormatDescriptionCreateFromH264ParameterSets(NULL, 2, sets, sizes, 4, &f);
            if (s != noErr) return s;
            if (!decoder || !VTDecompressionSessionCanAcceptFormatDescription(decoder, f)) {
                ks_test_decode_reset();
                s = VTDecompressionSessionCreate(NULL, f, NULL, (__bridge CFDictionaryRef)@{ (id)kCVPixelBufferPixelFormatTypeKey: @(kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange) }, NULL, &decoder);
                if (s != noErr) { CFRelease(f); return s; }
            }
            if (format) CFRelease(format);
            format = f;
        }
        if (!decoder) return -2;
        CMBlockBufferRef block = NULL;
        CMBlockBufferCreateWithMemoryBlock(NULL, NULL, avcc.length, NULL, NULL, 0, avcc.length, kCMBlockBufferAssureMemoryNowFlag, &block);
        CMBlockBufferReplaceDataBytes(avcc.bytes, block, 0, avcc.length);
        CMSampleBufferRef sample = NULL;
        size_t size = avcc.length;
        CMSampleBufferCreateReady(NULL, block, format, 1, 0, NULL, 1, &size, &sample);
        __block OSStatus result = -3;
        VTDecompressionSessionDecodeFrameWithOutputHandler(decoder, sample, 0, NULL, ^(OSStatus s, VTDecodeInfoFlags flags, CVImageBufferRef image, CMTime pts, CMTime duration) {
            result = s;
            if (s != noErr || !image) return;
            if (shown) CVPixelBufferRelease(shown);
            shown = CVPixelBufferRetain(image);
        });
        VTDecompressionSessionWaitForAsynchronousFrames(decoder);
        CFRelease(sample);
        CFRelease(block);
        return result;
    }
}

/// How close the last decoded picture is to the made-up one (dB; above 30 is good), or -1 for another size.
KS_API double ks_test_likeness(int32_t width, int32_t height, int32_t seed) {
    if (!shown || CVPixelBufferGetWidth(shown) != (size_t)width || CVPixelBufferGetHeight(shown) != (size_t)height) return -1;
    CVPixelBufferLockBaseAddress(shown, kCVPixelBufferLock_ReadOnly);
    const uint8_t *y = CVPixelBufferGetBaseAddressOfPlane(shown, 0);
    size_t row = CVPixelBufferGetBytesPerRowOfPlane(shown, 0);
    double sum = 0;
    for (int j = 0; j < height; j++) for (int i = 0; i < width; i++) { double d = y[j * row + i] - luma(i, j, seed, width); sum += d * d; }
    CVPixelBufferUnlockBaseAddress(shown, kCVPixelBufferLock_ReadOnly);
    return sum == 0 ? 99 : 10 * log10(255.0 * 255.0 * width * height / sum);
}

/// Writes the last decoded picture as a PNG file.
KS_API int32_t ks_test_save(const char *path) {
    @autoreleasepool {
        CGImageRef image = NULL;
        if (!shown || VTCreateCGImageFromCVPixelBuffer(shown, NULL, &image) != noErr) return 0;
        CGImageDestinationRef file = CGImageDestinationCreateWithURL((__bridge CFURLRef)[NSURL fileURLWithPath:@(path)], CFSTR("public.png"), 1, NULL);
        BOOL ok = NO;
        if (file) { CGImageDestinationAddImage(file, image, NULL); ok = CGImageDestinationFinalize(file); CFRelease(file); }
        CGImageRelease(image);
        return ok;
    }
}

// ---- The rest ---------------------------------------------------------------------------------------------

KS_API int32_t ks_test_screen_available(const char *prefix) { return KsVirtualScreenAvailable(@(prefix)); }
KS_API int32_t ks_test_running(int64_t session) { return [KsSession numbered:session] != nil; }

KS_API void ks_test_fit(double width, double height, double scale, double *out) {
    CGSize s = KsFit(CGSizeMake(width, height), scale);
    out[0] = s.width; out[1] = s.height;
}
KS_API void ks_test_clamp(double x, double y, double w, double h, double displayW, double displayH, double scale, double *out) {
    CGRect r = KsClamp(CGRectMake(x, y, w, h), CGSizeMake(displayW, displayH), scale);
    if (CGRectIsNull(r)) {
        out[0] = 0; out[1] = 0; out[2] = 0; out[3] = 0;
        return;
    }
    out[0] = r.origin.x; out[1] = r.origin.y; out[2] = r.size.width; out[3] = r.size.height;
}

/// Memory this process holds, in bytes, as Activity Monitor counts it.
KS_API int64_t ks_test_memory(void) {
    task_vm_info_data_t info;
    mach_msg_type_number_t count = TASK_VM_INFO_COUNT;
    return task_info(mach_task_self(), TASK_VM_INFO, (task_info_t)&info, &count) == KERN_SUCCESS ? (int64_t)info.phys_footprint : -1;
}

/// The number of this process's own window; 0 if there is none. Reads no other app's window.
KS_API int64_t ks_test_own_window(void) {
    @autoreleasepool {
        NSArray *all = CFBridgingRelease(CGWindowListCopyWindowInfo(kCGWindowListOptionOnScreenOnly, kCGNullWindowID));
        for (NSDictionary *w in all)
            if ([w[(id)kCGWindowOwnerPID] intValue] == getpid() && [w[(id)kCGWindowLayer] intValue] == 0) return [w[(id)kCGWindowNumber] longLongValue];
        return 0;
    }
}
