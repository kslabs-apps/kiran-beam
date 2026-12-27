// The orange outline around what the TV shows, and the stop button that stays on screen with it. Windows of
// Kiran Beam itself: the capture leaves the whole app out, so neither is ever in the picture.
#import "KsLive.h"
#import <AppKit/AppKit.h>

static const double kLine = 4, kBand = 12, kHandle = 26;
static const double kLeastWidth = 160, kLeastHeight = 90; // as in LiveState.kt
static const double kMenuBar = 40;

// ---- Places ---------------------------------------------------------------------------------------------

KsEdges KsEdgesAt(CGPoint p, CGRect a) {
    double left = fabs(p.x - CGRectGetMinX(a)), right = fabs(p.x - CGRectGetMaxX(a));
    double top = fabs(p.y - CGRectGetMinY(a)), bottom = fabs(p.y - CGRectGetMaxY(a));
    KsEdges x = left <= kHandle && left <= right ? KsEdgeLeft : right <= kHandle ? KsEdgeRight : 0;
    KsEdges y = top <= kHandle && top <= bottom ? KsEdgeTop : bottom <= kHandle ? KsEdgeBottom : 0;
    if (x && y) return x | y;
    // Between the corners only the handle in the middle resizes; the rest of the edge moves the frame.
    if (x && fabs(p.y - CGRectGetMidY(a)) <= kHandle) return x;
    if (y && fabs(p.x - CGRectGetMidX(a)) <= kHandle) return y;
    return 0;
}

static double between(double v, double least, double most) { return MAX(least, MIN(v, MAX(least, most))); }

CGRect KsDragged(CGRect a, KsEdges edges, CGSize by, CGRect d) {
    double w = MIN(kLeastWidth, d.size.width), h = MIN(kLeastHeight, d.size.height);
    double x0 = CGRectGetMinX(a), x1 = CGRectGetMaxX(a), y0 = CGRectGetMinY(a), y1 = CGRectGetMaxY(a);
    if (!edges) {
        double x = between(x0 + by.width, CGRectGetMinX(d), CGRectGetMaxX(d) - a.size.width);
        double y = between(y0 + by.height, CGRectGetMinY(d), CGRectGetMaxY(d) - a.size.height);
        return CGRectMake(x, y, a.size.width, a.size.height);
    }
    if (edges & KsEdgeLeft) x0 = between(x0 + by.width, CGRectGetMinX(d), x1 - w);
    if (edges & KsEdgeRight) x1 = between(x1 + by.width, x0 + w, CGRectGetMaxX(d));
    if (edges & KsEdgeTop) y0 = between(y0 + by.height, CGRectGetMinY(d), y1 - h);
    if (edges & KsEdgeBottom) y1 = between(y1 + by.height, y0 + h, CGRectGetMaxY(d));
    return CGRectMake(x0, y0, x1 - x0, y1 - y0);
}

void KsStrips(CGRect area, CGRect display, double t, CGRect out[4]) {
    CGRect o = CGRectInset(area, -t, -t);
    if (!CGRectIsNull(display)) o = CGRectIntersection(o, display); // at the display's edge the line moves inside
    out[0] = CGRectMake(o.origin.x, o.origin.y, o.size.width, t);
    out[1] = CGRectMake(o.origin.x, CGRectGetMaxY(o) - t, o.size.width, t);
    out[2] = CGRectMake(o.origin.x, o.origin.y + t, t, MAX(0, o.size.height - 2 * t));
    out[3] = CGRectMake(CGRectGetMaxX(o) - t, o.origin.y + t, t, MAX(0, o.size.height - 2 * t));
}

CGRect KsButtonPlace(CGRect a, CGSize s, CGRect d, BOOL whole) {
    if (whole) return CGRectMake(CGRectGetMidX(d) - s.width / 2, d.origin.y + kMenuBar, s.width, s.height);
    double y = CGRectGetMinY(a) - kBand - 6 - s.height;
    if (y < d.origin.y + kMenuBar) y = MAX(CGRectGetMinY(a) + kBand + 6, d.origin.y + kMenuBar);
    y = between(y, d.origin.y, CGRectGetMaxY(d) - s.height);
    return CGRectMake(between(CGRectGetMaxX(a) - s.width, d.origin.x, CGRectGetMaxX(d) - s.width), y, s.width, s.height);
}

// ---- Drawing --------------------------------------------------------------------------------------------

static void orange(CGContextRef c) { CGContextSetRGBFillColor(c, 1.0, 0.51, 0.10, 1); }

/// Draws in the outline's own coordinates (y downwards).
void KsDrawStrip(CGContextRef c, CGRect strip, CGRect a, BOOL movable) {
    if (!movable) { orange(c); CGContextFillRect(c, strip); return; }
    CGContextSetRGBFillColor(c, 0.08, 0.06, 0.04, 0.55); // the dashes stay visible on any colour
    CGContextFillRect(c, strip);
    orange(c);
    BOOL level = strip.size.width >= strip.size.height;
    double from = level ? CGRectGetMinX(strip) : CGRectGetMinY(strip), to = level ? CGRectGetMaxX(strip) : CGRectGetMaxY(strip);
    double middle = level ? CGRectGetMidY(strip) : CGRectGetMidX(strip);
    for (double at = from; at < to; at += 20) {
        double n = MIN(12, to - at);
        CGContextFillRect(c, level ? CGRectMake(at, middle - kLine / 2, n, kLine) : CGRectMake(middle - kLine / 2, at, kLine, n));
    }
    // Handles: the corners and the middle of each edge.
    double xs[] = { CGRectGetMinX(a) - kBand, CGRectGetMidX(a) - kHandle / 2, CGRectGetMaxX(a) + kBand - kHandle };
    double ys[] = { CGRectGetMinY(a) - kBand, CGRectGetMidY(a) - kHandle / 2, CGRectGetMaxY(a) + kBand - kHandle };
    for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) {
        if (i == 1 && j == 1) continue;
        CGRect part = CGRectIntersection(strip, CGRectInset(CGRectMake(xs[i], ys[j], kHandle, kHandle), -kBand, -kBand));
        // Along the strip only as long as a handle; across it the full width.
        CGRect handle = level ? CGRectIntersection(part, CGRectMake(xs[i], strip.origin.y, kHandle, strip.size.height))
                              : CGRectIntersection(part, CGRectMake(strip.origin.x, ys[j], strip.size.width, kHandle));
        if (!CGRectIsEmpty(handle)) CGContextFillRect(c, handle);
    }
}

// ---- Windows (all on the main thread) -------------------------------------------------------------------

@class KsOutline;

@interface KsEdgeView : NSView
@property (weak) KsOutline *owner;
@property CGRect strip;
@end

@interface KsStopButton : NSButton
@end
@implementation KsStopButton
- (BOOL)acceptsFirstMouse:(NSEvent *)event { return YES; }
@end

/// The orange pill: dots to drag it by, and the button.
@interface KsStopView : NSView
@end
@implementation KsStopView
- (void)drawRect:(NSRect)dirty {
    [[NSColor colorWithSRGBRed:1.0 green:0.51 blue:0.10 alpha:1] setFill];
    [[NSBezierPath bezierPathWithRoundedRect:self.bounds xRadius:9 yRadius:9] fill];
    [[NSColor colorWithWhite:0 alpha:0.55] setFill];
    for (int i = 0; i < 6; i++)
        [[NSBezierPath bezierPathWithOvalInRect:NSMakeRect(9 + 5 * (i % 2), NSMidY(self.bounds) - 6.5 + 5 * (i / 2), 3, 3)] fill];
}
- (BOOL)acceptsFirstMouse:(NSEvent *)event { return YES; }
- (BOOL)mouseDownCanMoveWindow { return YES; }
@end

@interface KsOutline : NSObject
- (void)press:(CGPoint)p;
- (void)drag:(CGPoint)p;
- (void)move:(CGRect)area;
- (void)stopButton:(NSString *)title;
- (void)close;
- (void)draw:(CGContextRef)c strip:(CGRect)strip;
- (NSCursor *)cursorAt:(CGPoint)p;
@end

static KsOutline *current; // there is one showing at a time
static int64_t currentNumber;

static double mainHeight(void) { return CGDisplayBounds(CGMainDisplayID()).size.height; }
/// Between "points from the top left corner" and AppKit's, which count from the bottom.
static NSRect flipped(CGRect r) { return NSMakeRect(r.origin.x, mainHeight() - CGRectGetMaxY(r), r.size.width, r.size.height); }
static CGPoint mouse(void) { NSPoint p = NSEvent.mouseLocation; return CGPointMake(p.x, mainHeight() - p.y); }

@implementation KsOutline {
    KsWhat _what;
    CGWindowID _window;
    CGRect _display, _area, _dragArea;
    CGPoint _dragFrom;
    KsEdges _dragEdges;
    KsMovedCallback _moved;
    KsPressedCallback _pressed;
    NSMutableArray<NSPanel *> *_edges;
    NSPanel *_stop;
    dispatch_source_t _watch;
    BOOL _hidden;
}

- (instancetype)initWithWhat:(KsWhat)what target:(int64_t)target area:(CGRect)area moved:(KsMovedCallback)moved pressed:(KsPressedCallback)pressed {
    self = [super init];
    _what = what;
    _moved = moved;
    _pressed = pressed;
    _edges = [NSMutableArray new];
    _display = CGDisplayBounds(what == KsWhatPart || what == KsWhatWhole ? (CGDirectDisplayID)target : CGMainDisplayID());
    _area = what == KsWhatPart ? CGRectOffset(area, _display.origin.x, _display.origin.y) : _display;
    if (what == KsWhatWindow) {
        _window = (CGWindowID)target;
        _hidden = YES; // until its place is known
    }
    if (what != KsWhatSecondScreen) for (int i = 0; i < 4; i++) {
        NSPanel *p = [self panel];
        p.ignoresMouseEvents = what != KsWhatPart;
        KsEdgeView *v = [KsEdgeView new];
        v.owner = self;
        p.contentView = v;
        [_edges addObject:p];
    }
    [self place];
    if (what == KsWhatWindow) {
        [self follow];
        __weak KsOutline *me = self;
        _watch = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, dispatch_get_main_queue());
        [self followEvery:0.2];
        dispatch_source_set_event_handler(_watch, ^{ [me follow]; });
        dispatch_resume(_watch);
    } else [self show];
    return self;
}

- (NSPanel *)panel {
    NSPanel *p = [[NSPanel alloc] initWithContentRect:NSMakeRect(0, 0, 10, 10)
                                            styleMask:NSWindowStyleMaskBorderless | NSWindowStyleMaskNonactivatingPanel
                                              backing:NSBackingStoreBuffered defer:YES];
    p.opaque = NO;
    p.backgroundColor = NSColor.clearColor;
    p.hasShadow = NO;
    p.releasedWhenClosed = NO;
    p.hidesOnDeactivate = NO;
    p.canHide = NO; // "Hide Kiran Beam" must not hide what the TV shows
    p.excludedFromWindowsMenu = YES;
    p.animationBehavior = NSWindowAnimationBehaviorNone;
    p.collectionBehavior = NSWindowCollectionBehaviorCanJoinAllSpaces | NSWindowCollectionBehaviorFullScreenAuxiliary |
        NSWindowCollectionBehaviorStationary | NSWindowCollectionBehaviorIgnoresCycle;
    // Around a window it lies just over that window, not over others in front of it.
    p.level = _what == KsWhatWindow ? NSNormalWindowLevel : NSStatusWindowLevel;
    return p;
}

- (void)place {
    CGRect strips[4];
    KsStrips(_area, _what == KsWhatWindow ? CGRectNull : _display, _what == KsWhatPart ? kBand : kLine, strips);
    for (NSUInteger i = 0; i < _edges.count; i++) {
        KsEdgeView *v = (KsEdgeView *)_edges[i].contentView;
        v.strip = strips[i];
        [_edges[i] setFrame:flipped(strips[i]) display:NO];
        v.needsDisplay = YES;
    }
    [self placeStop];
}

- (void)placeStop {
    if (!_stop) return;
    CGRect display = _display;
    if (_what == KsWhatWindow) { // the display the window is on
        CGDirectDisplayID d;
        uint32_t n = 0;
        if (CGGetDisplaysWithRect(_area, 1, &d, &n) == kCGErrorSuccess && n > 0) display = CGDisplayBounds(d);
    }
    [_stop setFrame:flipped(KsButtonPlace(_area, _stop.frame.size, display, _what == KsWhatWhole || _what == KsWhatSecondScreen)) display:YES];
}

- (void)show {
    if (_what != KsWhatWindow) for (NSPanel *p in _edges) [p orderFrontRegardless];
    [_stop orderFrontRegardless];
}

- (void)followEvery:(double)seconds {
    int64_t ns = (int64_t)(seconds * NSEC_PER_SEC);
    dispatch_source_set_timer(_watch, dispatch_time(DISPATCH_TIME_NOW, ns), ns, ns / 4);
}

/// Goes with the window: five looks a second while it stands still, sixty while it moves.
- (void)follow {
    NSArray *found = CFBridgingRelease(CGWindowListCopyWindowInfo(kCGWindowListOptionIncludingWindow, _window));
    NSDictionary *info = found.firstObject;
    CGRect b;
    BOOL seen = [info[(id)kCGWindowIsOnscreen] boolValue] && CGRectMakeWithDictionaryRepresentation((__bridge CFDictionaryRef)info[(id)kCGWindowBounds], &b);
    if (!seen) { // minimised, on another desktop, or closed
        if (!_hidden) for (NSPanel *p in _edges) [p orderOut:nil];
        _hidden = YES;
        return;
    }
    BOOL moved = !CGRectEqualToRect(b, _area);
    if (moved) { _area = b; [self place]; }
    if (_watch) [self followEvery:moved ? 1.0 / 60 : 0.2];
    NSArray *above = CFBridgingRelease(CGWindowListCopyWindowInfo(kCGWindowListOptionOnScreenAboveWindow, _window));
    if (_hidden || [[above.lastObject objectForKey:(id)kCGWindowOwnerPID] intValue] != getpid())
        for (NSPanel *p in _edges) [p orderWindow:NSWindowAbove relativeTo:_window];
    _hidden = NO;
}

- (void)press:(CGPoint)p {
    _dragFrom = p;
    _dragArea = _area;
    _dragEdges = KsEdgesAt(p, _area);
}

- (void)drag:(CGPoint)p {
    if (_what != KsWhatPart) return;
    CGRect to = KsDragged(_dragArea, _dragEdges, CGSizeMake(p.x - _dragFrom.x, p.y - _dragFrom.y), _display);
    if (CGRectEqualToRect(to, _area)) return;
    _area = to;
    [self place];
    _moved(currentNumber, to.origin.x - _display.origin.x, to.origin.y - _display.origin.y, to.size.width, to.size.height);
}

- (void)move:(CGRect)area {
    if (_what != KsWhatPart) return;
    _area = CGRectOffset(area, _display.origin.x, _display.origin.y);
    [self place];
}

- (void)stopButton:(NSString *)title {
    if (_stop) return;
    KsStopButton *b = [KsStopButton buttonWithTitle:title target:self action:@selector(stopPressed)];
    b.bordered = NO;
    b.attributedTitle = [[NSAttributedString alloc] initWithString:title attributes:@{
        NSFontAttributeName: [NSFont systemFontOfSize:14 weight:NSFontWeightSemibold], NSForegroundColorAttributeName: NSColor.blackColor }];
    b.accessibilityLabel = title;
    NSSize text = b.attributedTitle.size;
    NSSize size = NSMakeSize(ceil(text.width) + 24 + 14, 34);
    b.frame = NSMakeRect(24, 0, size.width - 24, size.height);
    _stop = [self panel];
    _stop.level = NSStatusWindowLevel; // always to be reached
    _stop.movableByWindowBackground = YES;
    _stop.title = title;
    KsStopView *v = [[KsStopView alloc] initWithFrame:NSMakeRect(0, 0, size.width, size.height)];
    [v addSubview:b];
    [_stop setContentSize:size];
    _stop.contentView = v;
    [self placeStop];
    [self show];
}

- (void)stopPressed { _pressed(currentNumber); }

- (void)close {
    if (_watch) dispatch_source_cancel(_watch);
    _watch = nil;
    for (NSPanel *p in _edges) [p close];
    [_stop close];
    _edges = nil;
    _stop = nil;
}

- (void)draw:(CGContextRef)c strip:(CGRect)strip { KsDrawStrip(c, strip, _area, _what == KsWhatPart); }
- (NSCursor *)cursorAt:(CGPoint)p {
    KsEdges e = KsEdgesAt(p, _area);
    if (!e) return NSCursor.openHandCursor;
    if (e == KsEdgeLeft || e == KsEdgeRight) return NSCursor.resizeLeftRightCursor;
    if (e == KsEdgeTop || e == KsEdgeBottom) return NSCursor.resizeUpDownCursor;
    return NSCursor.crosshairCursor;
}
@end

@implementation KsEdgeView
- (void)drawRect:(NSRect)dirty {
    CGContextRef c = NSGraphicsContext.currentContext.CGContext;
    CGContextTranslateCTM(c, -_strip.origin.x, CGRectGetMaxY(_strip));
    CGContextScaleCTM(c, 1, -1);
    [self.owner draw:c strip:_strip];
}
- (BOOL)acceptsFirstMouse:(NSEvent *)event { return YES; }
- (void)updateTrackingAreas {
    for (NSTrackingArea *t in self.trackingAreas.copy) [self removeTrackingArea:t];
    [self addTrackingArea:[[NSTrackingArea alloc] initWithRect:NSZeroRect
        options:NSTrackingMouseMoved | NSTrackingMouseEnteredAndExited | NSTrackingActiveAlways | NSTrackingInVisibleRect owner:self userInfo:nil]];
    [super updateTrackingAreas];
}
- (void)mouseMoved:(NSEvent *)event { [[self.owner cursorAt:mouse()] set]; }
- (void)mouseExited:(NSEvent *)event { [NSCursor.arrowCursor set]; }
- (void)mouseDown:(NSEvent *)event { [self.owner press:mouse()]; }
- (void)mouseDragged:(NSEvent *)event { [self.owner drag:mouse()]; }
@end

// ---- For Kotlin -----------------------------------------------------------------------------------------

static void onMain(int64_t number, void (^block)(KsOutline *)) {
    dispatch_async(dispatch_get_main_queue(), ^{ @autoreleasepool { if (current && currentNumber == number) block(current); } });
}

/// `target`: the window, or the display. The rectangle is for a part only, in points of its display.
KS_API void ks_outline_show(int64_t number, int32_t what, int64_t target, double x, double y, double width, double height,
                            KsMovedCallback moved, KsPressedCallback pressed) {
    dispatch_async(dispatch_get_main_queue(), ^{
        @autoreleasepool {
            [current close];
            currentNumber = number;
            current = [[KsOutline alloc] initWithWhat:what target:target area:CGRectMake(x, y, width, height) moved:moved pressed:pressed];
        }
    });
}
KS_API void ks_outline_move(int64_t number, double x, double y, double width, double height) {
    onMain(number, ^(KsOutline *o) { [o move:CGRectMake(x, y, width, height)]; });
}
KS_API void ks_outline_stop_button(int64_t number, const char *title) {
    NSString *t = @(title);
    onMain(number, ^(KsOutline *o) { [o stopButton:t]; });
}
KS_API void ks_outline_close(int64_t number) {
    onMain(number, ^(KsOutline *o) { [o close]; current = nil; });
}

KS_API int32_t ks_live_display_size(int64_t display, double *out) {
    CGRect b = CGDisplayBounds((CGDirectDisplayID)display);
    out[0] = b.size.width;
    out[1] = b.size.height;
    return !CGRectIsEmpty(b);
}
