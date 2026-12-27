// The added screen. CGVirtualDisplay is a private part of CoreGraphics: everything about it is in this
// file, looked up at run time, so a macOS without it only loses the second screen (canAddScreen() is false).
#import "KsLive.h"

// The shapes of the private classes, checked against the methods macOS 27.3 has. Never linked: only names.
@protocol KsDescriptor
- (void)setQueue:(dispatch_queue_t)queue;
- (void)setName:(NSString *)name;
- (void)setMaxPixelsWide:(uint32_t)pixels;
- (void)setMaxPixelsHigh:(uint32_t)pixels;
- (void)setSizeInMillimeters:(CGSize)size;
- (void)setVendorID:(uint32_t)number;
- (void)setProductID:(uint32_t)number;
- (void)setSerialNum:(uint32_t)number;
- (void)setTerminationHandler:(void (^)(id, id))handler;
@end
@protocol KsMode
- (instancetype)initWithWidth:(uint32_t)width height:(uint32_t)height refreshRate:(double)rate;
@end
@protocol KsSettings
- (void)setHiDPI:(uint32_t)on;
- (void)setModes:(NSArray *)modes;
@end
@protocol KsDisplay
- (instancetype)initWithDescriptor:(id)descriptor;
- (BOOL)applySettings:(id)settings;
- (uint32_t)displayID;
@end

static BOOL has(NSString *name, NSArray<NSString *> *selectors) {
    Class c = NSClassFromString(name);
    if (!c) return NO;
    for (NSString *s in selectors) if (![c instancesRespondToSelector:NSSelectorFromString(s)]) return NO;
    return YES;
}

BOOL KsVirtualScreenAvailable(NSString *prefix) {
    return has(prefix, @[ @"initWithDescriptor:", @"applySettings:", @"displayID" ]) &&
        has([prefix stringByAppendingString:@"Descriptor"], @[
            @"setQueue:", @"setName:", @"setMaxPixelsWide:", @"setMaxPixelsHigh:", @"setSizeInMillimeters:",
            @"setVendorID:", @"setProductID:", @"setSerialNum:", @"setTerminationHandler:"
        ]) &&
        has([prefix stringByAppendingString:@"Settings"], @[ @"setHiDPI:", @"setModes:" ]) &&
        has([prefix stringByAppendingString:@"Mode"], @[ @"initWithWidth:height:refreshRate:" ]);
}

id KsVirtualScreenCreate(CGDirectDisplayID *display, dispatch_queue_t queue, void (^gone)(void)) {
    if (!KsVirtualScreenAvailable(@"CGVirtualDisplay")) return nil;
    @autoreleasepool {
        @try {
            id<KsDescriptor> d = [NSClassFromString(@"CGVirtualDisplayDescriptor") new];
            [d setQueue:queue];
            [d setName:@"Kiran Beam: TV"];
            [d setMaxPixelsWide:1920];
            [d setMaxPixelsHigh:1080];
            [d setSizeInMillimeters:CGSizeMake(531, 299)]; // 24 inch: normal size text at 1920 x 1080
            // The same identity each time, so macOS remembers where the screen stood.
            [d setVendorID:0x4B53];
            [d setProductID:0x4254];
            [d setSerialNum:1];
            [d setTerminationHandler:^(id a, id b) { gone(); }];
            id<KsMode> mode = [(id<KsMode>)[NSClassFromString(@"CGVirtualDisplayMode") alloc] initWithWidth:1920 height:1080 refreshRate:60];
            id<KsSettings> settings = [NSClassFromString(@"CGVirtualDisplaySettings") new];
            [settings setHiDPI:0];
            if (!mode) return nil;
            [settings setModes:@[ mode ]];
            id<KsDisplay> screen = [(id<KsDisplay>)[NSClassFromString(@"CGVirtualDisplay") alloc] initWithDescriptor:d];
            if (!screen || ![screen applySettings:settings] || [screen displayID] == kCGNullDirectDisplay) return nil;
            *display = [screen displayID];
            return screen;
        } @catch (NSException *e) {
            NSLog(@"Kiran Beam: macOS did not add the screen: %@", e.name);
            return nil;
        }
    }
}
