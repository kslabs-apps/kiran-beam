// Only in the test build of the library: the outline's places, a drawing of it, and its windows, which are
// made but never come onto the screen.
#import "../../main/native/KsLive.h"
#import <AppKit/AppKit.h>
#import <ImageIO/ImageIO.h>
#import <objc/runtime.h>

@protocol KsDragging
- (void)press:(CGPoint)p;
- (void)drag:(CGPoint)p;
@end

static CGRect rect(const double *a) { return CGRectMake(a[0], a[1], a[2], a[3]); }
static void put(CGRect r, double *out) { out[0] = r.origin.x; out[1] = r.origin.y; out[2] = r.size.width; out[3] = r.size.height; }

KS_API int32_t ks_test_outline_drag(const double *area, double pressX, double pressY, double byX, double byY, double displayW, double displayH, double *out) {
    KsEdges e = KsEdgesAt(CGPointMake(pressX, pressY), rect(area));
    put(KsDragged(rect(area), e, CGSizeMake(byX, byY), CGRectMake(0, 0, displayW, displayH)), out);
    return e;
}
/// Without a display (width 0) the strips are for a window.
KS_API void ks_test_outline_strips(const double *area, double displayW, double displayH, double thick, double *out) {
    CGRect strips[4];
    KsStrips(rect(area), displayW > 0 ? CGRectMake(0, 0, displayW, displayH) : CGRectNull, thick, strips);
    for (int i = 0; i < 4; i++) put(strips[i], out + 4 * i);
}
KS_API void ks_test_outline_button(const double *area, double w, double h, double displayW, double displayH, int32_t whole, double *out) {
    put(KsButtonPlace(rect(area), CGSizeMake(w, h), CGRectMake(0, 0, displayW, displayH), whole), out);
}

KS_API int32_t ks_test_outline_draw(const char *path, double width, double height, const double *area, int32_t movable) {
    @autoreleasepool {
        CGColorSpaceRef space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
        CGContextRef c = CGBitmapContextCreate(NULL, width * 2, height * 2, 8, 0, space, (CGBitmapInfo)kCGImageAlphaPremultipliedLast);
        CGContextSetRGBFillColor(c, 1, 1, 1, 1);
        CGContextFillRect(c, CGRectMake(0, 0, width * 2, height * 2));
        CGContextSetRGBFillColor(c, 0.1, 0.1, 0.12, 1); // half of the page dark
        CGContextFillRect(c, CGRectMake(width, 0, width, height * 2));
        CGContextTranslateCTM(c, 0, height * 2);
        CGContextScaleCTM(c, 2, -2);
        CGRect strips[4];
        KsStrips(rect(area), CGRectMake(0, 0, width, height), movable ? 12 : 4, strips);
        for (int i = 0; i < 4; i++) KsDrawStrip(c, strips[i], rect(area), movable);
        CGImageRef image = CGBitmapContextCreateImage(c);
        NSURL *url = [NSURL fileURLWithPath:@(path)];
        CGImageDestinationRef to = CGImageDestinationCreateWithURL((__bridge CFURLRef)url, CFSTR("public.png"), 1, NULL);
        CGImageDestinationAddImage(to, image, NULL);
        BOOL ok = CGImageDestinationFinalize(to);
        CFRelease(to); CGImageRelease(image); CGContextRelease(c); CGColorSpaceRelease(space);
        return ok;
    }
}

// ---- The real windows, kept off the screen ----------------------------------------------------------------

static int asked; // how often a window would have come onto the screen

static BOOL onMain(void (^block)(void)) {
    dispatch_semaphore_t done = dispatch_semaphore_create(0);
    dispatch_async(dispatch_get_main_queue(), ^{ @autoreleasepool { block(); } dispatch_semaphore_signal(done); });
    return dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC)) == 0;
}

/// Before any test makes a window: nothing this process does can put one on the screen.
KS_API int32_t ks_test_never_on_screen(void) {
    return onMain(^{
        [NSApplication sharedApplication].activationPolicy = NSApplicationActivationPolicyProhibited;
        IMP front = imp_implementationWithBlock(^(NSWindow *w) { asked++; });
        IMP order = imp_implementationWithBlock(^(NSWindow *w, NSWindowOrderingMode m, NSInteger other) { asked++; });
        IMP show = imp_implementationWithBlock(^(NSWindow *w, id sender) { asked++; });
        method_setImplementation(class_getInstanceMethod(NSWindow.class, @selector(orderFrontRegardless)), front);
        method_setImplementation(class_getInstanceMethod(NSWindow.class, @selector(orderWindow:relativeTo:)), order);
        method_setImplementation(class_getInstanceMethod(NSWindow.class, @selector(orderFront:)), show);
        method_setImplementation(class_getInstanceMethod(NSWindow.class, @selector(makeKeyAndOrderFront:)), show);
    });
}

static NSArray<NSPanel *> *panels(void) {
    NSMutableArray *found = [NSMutableArray new];
    for (NSWindow *w in NSApp.windows) if ([w isKindOfClass:NSPanel.class] && w.contentView) [found addObject:w];
    return found;
}

/// Six numbers for each window: place (from the top left), whether clicks pass through, whether it takes the keyboard. Then `asked`.
KS_API int32_t ks_test_panels(double *out, int32_t room) {
    __block int32_t n = 0;
    if (!onMain(^{
        double height = CGDisplayBounds(CGMainDisplayID()).size.height;
        for (NSPanel *p in panels()) if (n < room) {
            NSRect f = p.frame;
            put(CGRectMake(f.origin.x, height - NSMaxY(f), f.size.width, f.size.height), out + 6 * n);
            out[6 * n + 4] = p.ignoresMouseEvents;
            out[6 * n + 5] = p.isVisible || p.canBecomeKeyWindow;
            n++;
        }
        out[6 * n] = asked;
    })) return -1;
    return n;
}

/// Drags the frame by its top edge, a quarter along, as the mouse would.
KS_API int32_t ks_test_panel_drag(double byX, double byY) {
    __block int32_t ok = 0;
    onMain(^{
        for (NSPanel *p in panels()) if ([NSStringFromClass(p.contentView.class) isEqualToString:@"KsEdgeView"]) {
            double height = CGDisplayBounds(CGMainDisplayID()).size.height;
            CGPoint at = CGPointMake(NSMinX(p.frame) + p.frame.size.width / 4, height - NSMidY(p.frame));
            id<KsDragging> owner = [p.contentView valueForKey:@"owner"];
            [owner press:at];
            [owner drag:CGPointMake(at.x + byX, at.y + byY)];
            ok = 1;
            return;
        }
    });
    return ok;
}

/// Presses the stop button; the number of characters a screen reader reads, or 0 without a button.
KS_API int32_t ks_test_panel_stop(void) {
    __block int32_t read = 0;
    onMain(^{
        for (NSPanel *p in panels()) for (NSView *v in p.contentView.subviews) if ([v isKindOfClass:NSButton.class]) {
            read = (int32_t)[(NSButton *)v accessibilityLabel].length;
            [(NSButton *)v performClick:nil];
            return;
        }
    });
    return read;
}
