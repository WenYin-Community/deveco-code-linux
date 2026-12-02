// In-process macOS notification shim for the DevEco Code IntelliJ plugin.
//
// Mirrors native/notify/win32/notify_shim.cpp: the host process loads
// this dylib through JNA, shows notifications through NSUserNotificationCenter
// and receives activations (body click, action button, reply text) through a
// plain C function pointer. No helper process, no socket, no payload files.
//
// The legacy backend is deliberate: the IDE's own system notifications
// (tests/build) use NSUserNotificationCenter, and macOS refuses to mix a modern
// UNUserNotificationCenter client with a legacy one in the same bundle.
//
// Contract for both hosts (JNA and bun:ffi):
// - Every export is safe to call from any thread and never raises: Objective-C
//   exceptions are converted to a failure return plus DevNotifyLastError().
// - The activation callback runs on the main thread after the delegate translates
//   the legacy activation type into the same ids the modern API used. Hosts must
//   hand work off to their own thread; the strings are only valid during the call.
// - DevNotifyInit is idempotent. Only a real .app bundle is supported.
//
// Known platform constraint: macOS attributes a notification to the bundle that
// owns the process. When loaded by the IDE this is the IDE's own bundle, so the
// banner shows the IDE identity. Notifications can only use the host app icon.

#import <Foundation/Foundation.h>
#import <objc/runtime.h>

#include <string.h>

// The whole NSUserNotification family is deprecated since macOS 11; the platform
// still uses it for its own notifications, so the shim matches it on purpose.
#pragma clang diagnostic ignored "-Wdeprecated-declarations"

#define DEV_EXPORT __attribute__((visibility("default")))

/** Maximum actions attached to one notification. */
static const NSUInteger kMaxActions = 4;

// Keep in sync with include/notify_shim.h.
static const int kApiVersion = 2;

/** Bound for activations queued while no callback is registered. */
static const NSUInteger kMaxPendingActivations = 64;

/** Action id the shim reports when the notification body itself is clicked. */
static NSString* const kDefaultActionId = @"com.apple.UNNotificationDefaultActionIdentifier";
/** Action id carrying the typed reply text. */
static NSString* const kReplyActionId = @"reply";

@class DevNotifyDelegate;

typedef void (*DevNotifyCallback)(const char* id_utf8,
                                    const char* action_utf8,
                                    const char* input_utf8,
                                    void* user);

/** Serializes every entry point: the notification ledger is process-global state. */
static NSObject* g_lock = nil;

static DevNotifyCallback g_callback = NULL;
static void* g_user = NULL;
static char g_last_error[1024] = {0};
static BOOL g_initialized = NO;
static DevNotifyDelegate* g_delegate = nil;
/** Platform delegate captured when the shim took over the notification center. */
static id g_prev_delegate = nil;
/** Original -[NSUserNotificationCenter setDelegate:] captured by the swizzle. */
static IMP g_original_setDelegate = NULL;
static BOOL g_swizzled = NO;

/** Identifier -> delivered notification, so close can remove the right object. */
static NSMutableDictionary<NSString*, NSUserNotification*>* g_notes = nil;
static long long g_handle_seq = 0;
/** Activations queued for DevNotifyPoll when no callback is registered. */
static NSMutableArray<NSArray<NSString*>*>* g_pending = nil;

static void set_error(NSString* message) {
    NSString* text = message ?: @"unknown error";
    const char* utf8 = text.UTF8String;
    if (utf8 == NULL) {
        g_last_error[0] = 0;
        return;
    }
    strncpy(g_last_error, utf8, sizeof(g_last_error) - 1);
    g_last_error[sizeof(g_last_error) - 1] = 0;
}

static NSObject* lock_token(void) {
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        g_lock = [[NSObject alloc] init];
    });
    return g_lock;
}

/**
 * The legacy API does not abort without a bundle identity, but macOS has no
 * notification-center client to attribute the request to and drops it silently
 * (verified: a bare executable produced no usernoted record, while the same
 * binary inside a minimal .app registered and prompted). Reject early so hosts
 * report "unsupported" instead of a false success.
 */
static BOOL require_bundle(void) {
    NSBundle* bundle = [NSBundle mainBundle];
    if (bundle.bundleIdentifier.length > 0 &&
        [bundle.bundleURL.pathExtension.lowercaseString isEqualToString:@"app"]) {
        return YES;
    }
    set_error(@"process is not an .app bundle; notifications unavailable");
    return NO;
}

/**
 * Keeps the shim as the notification-center delegate while remembering whoever
 * the host tried to install. The IntelliJ platform sets its own delegate the
 * first time it needs a system notification; without this swizzle that would
 * silently take activation handling away from the shim.
 */
static void dev_setDelegate(id self, SEL _cmd, id delegate) {
    if (g_original_setDelegate == NULL) return;
    if (delegate == g_delegate) {
        ((void (*)(id, SEL, id))g_original_setDelegate)(self, _cmd, delegate);
        return;
    }
    id target = nil;
    @synchronized(lock_token()) {
        if (g_delegate == nil) {
            g_prev_delegate = delegate;
            target = delegate;
        } else {
            g_prev_delegate = delegate;
            target = g_delegate;
        }
    }
    ((void (*)(id, SEL, id))g_original_setDelegate)(self, _cmd, target);
}

// NSUserNotificationCenterDelegate. Runs for interactions with notifications
// created by this shim; notifications from other components are ignored here.
@interface DevNotifyDelegate : NSObject <NSUserNotificationCenterDelegate>
@end

@implementation DevNotifyDelegate

- (void)userNotificationCenter:(NSUserNotificationCenter*)center
       didActivateNotification:(NSUserNotification*)notification {
    @autoreleasepool {
        @try {
            NSString* identifier = notification.identifier ?: @"";
            BOOL ours = NO;
            @synchronized(lock_token()) {
                ours = identifier.length > 0 && g_notes[identifier] != nil;
            }
            if (!ours) {
                id prev = nil;
                @synchronized(lock_token()) {
                    prev = g_prev_delegate;
                }
                if (prev != nil &&
                    [prev respondsToSelector:@selector(userNotificationCenter:didActivateNotification:)]) {
                    [prev userNotificationCenter:center didActivateNotification:notification];
                }
                return;
            }

            NSString* action = nil;
            NSString* input = @"";
            switch (notification.activationType) {
                case NSUserNotificationActivationTypeContentsClicked:
                    action = kDefaultActionId;
                    break;
                case NSUserNotificationActivationTypeReplied:
                    action = kReplyActionId;
                    input = notification.response.string ?: @"";
                    break;
                case NSUserNotificationActivationTypeAdditionalActionClicked:
                    action = notification.additionalActivationAction.identifier ?: @"";
                    break;
                case NSUserNotificationActivationTypeActionButtonClicked:
                    // hasActionButton defaults to YES, so macOS always renders the
                    // legacy primary button ("Show"/"Open"); treat it as opening
                    // the session, same as a body click.
                    action = kDefaultActionId;
                    break;
                default:
                    return;
            }
            if (action.length == 0) return;

            DevNotifyCallback callback = NULL;
            void* user = NULL;
            @synchronized(lock_token()) {
                callback = g_callback;
                user = g_user;
                if (callback == NULL) {
                    // Polling host: keep the activation until DevNotifyPoll.
                    if (g_pending == nil) g_pending = [NSMutableArray array];
                    if (g_pending.count >= kMaxPendingActivations) {
                        [g_pending removeObjectAtIndex:0];
                    }
                    [g_pending addObject:@[ identifier, action, input ]];
                }
            }
            if (callback != NULL) {
                callback(identifier.UTF8String, action.UTF8String, input.UTF8String, user);
            }
        } @catch (NSException* exception) {
            NSLog(@"[deveco-notify] activation failed: %@", exception.reason);
        }
    }
}

// The IDE window may be in the foreground: still banner the notification so the
// user sees the same behaviour as on Windows.
- (BOOL)userNotificationCenter:(NSUserNotificationCenter*)center
     shouldPresentNotification:(NSUserNotification*)notification {
    NSString* identifier = notification.identifier ?: @"";
    BOOL ours = NO;
    id prev = nil;
    @synchronized(lock_token()) {
        ours = identifier.length > 0 && g_notes[identifier] != nil;
        prev = g_prev_delegate;
    }
    if (!ours && prev != nil && [prev respondsToSelector:_cmd]) {
        return [prev userNotificationCenter:center shouldPresentNotification:notification];
    }
    return YES;
}

- (void)userNotificationCenter:(NSUserNotificationCenter*)center
         didDeliverNotification:(NSUserNotification*)notification {
    id prev = nil;
    @synchronized(lock_token()) {
        prev = g_prev_delegate;
    }
    if (prev != nil && [prev respondsToSelector:_cmd]) {
        [prev userNotificationCenter:center didDeliverNotification:notification];
    }
}

@end

DEV_EXPORT int DevNotifyInit(const char* app_name_utf8) {
    (void)app_name_utf8;
    @autoreleasepool {
        @try {
            @synchronized(lock_token()) {
                if (g_initialized) return 0;
                if (!require_bundle()) return 1;
                NSUserNotificationCenter* center = [NSUserNotificationCenter defaultUserNotificationCenter];
                if (center == nil) {
                    set_error(@"NSUserNotificationCenter unavailable");
                    return 1;
                }
                if (g_notes == nil) g_notes = [NSMutableDictionary dictionary];
                if (g_delegate == nil) g_delegate = [[DevNotifyDelegate alloc] init];
                if (!g_swizzled) {
                    Method m = class_getInstanceMethod([NSUserNotificationCenter class], @selector(setDelegate:));
                    if (m != NULL) {
                        g_original_setDelegate = method_getImplementation(m);
                        method_setImplementation(m, (IMP)dev_setDelegate);
                        g_swizzled = YES;
                    }
                }
                if (center.delegate != g_delegate) {
                    g_prev_delegate = center.delegate;
                    center.delegate = g_delegate;
                }
                g_initialized = YES;
                return 0;
            }
        } @catch (NSException* exception) {
            set_error(exception.reason ?: exception.name);
            return 1;
        }
    }
}

/**
 * The legacy backend has no notification-settings API. Keep the export for ABI
 * compatibility and report "unknown" so hosts do not invent an authorization
 * state.
 */
DEV_EXPORT int DevNotifyAuthorizationStatus(void) {
    return -1;
}

/** Legacy backend: alert settings are not exposed; see above. */
DEV_EXPORT int DevNotifyAlertSetting(void) {
    return -1;
}

/** Legacy backend: no settings snapshot exists. */
DEV_EXPORT int DevNotifySettingsSnapshot(int32_t* out, int32_t capacity) {
    (void)out;
    (void)capacity;
    return -1;
}

// json: {"id","title","body","actions":[{"id","label","destructive"}],"reply":true,"placeholder"}
DEV_EXPORT long DevNotifyShow(const char* json_utf8) {
    @autoreleasepool {
        @try {
            if (json_utf8 == NULL) {
                set_error(@"empty payload");
                return 0;
            }
            NSData* data = [NSData dataWithBytes:json_utf8 length:strlen(json_utf8)];
            NSError* parse_error = nil;
            NSDictionary* payload = [NSJSONSerialization JSONObjectWithData:data
                                                                    options:0
                                                                      error:&parse_error];
            if (![payload isKindOfClass:[NSDictionary class]]) {
                set_error(parse_error.localizedDescription ?: @"payload is not a JSON object");
                return 0;
            }
            NSString* identifier = [payload[@"id"] description];
            if (identifier.length == 0) {
                set_error(@"payload has no id");
                return 0;
            }
            if (!g_initialized && DevNotifyInit(NULL) != 0) return 0;
            if (!require_bundle()) return 0;

            NSUserNotificationCenter* center = [NSUserNotificationCenter defaultUserNotificationCenter];
            if (center == nil) {
                set_error(@"NSUserNotificationCenter unavailable");
                return 0;
            }
            // A platform component may have installed its delegate since the last
            // delivery; take it back and remember it for forwarding.
            @synchronized(lock_token()) {
                if (center.delegate != g_delegate) {
                    g_prev_delegate = center.delegate;
                    center.delegate = g_delegate;
                }
            }

            NSString* title = [payload[@"title"] description] ?: @"";
            NSString* body = [payload[@"body"] description] ?: @"";
            NSArray* actions = [payload[@"actions"] isKindOfClass:[NSArray class]]
                ? payload[@"actions"]
                : @[];
            BOOL with_reply = [payload[@"reply"] boolValue];
            NSString* placeholder = [payload[@"placeholder"] description] ?: @"";

            NSUserNotification* notification = [[NSUserNotification alloc] init];
            notification.identifier = identifier;
            notification.title = title;
            notification.informativeText = body;
            notification.soundName = NSUserNotificationDefaultSoundName;
            notification.userInfo = @{ @"devecoNotify": @YES, @"id": identifier };

            NSMutableArray<NSUserNotificationAction*>* built =
                [NSMutableArray arrayWithCapacity:MIN(actions.count, kMaxActions)];
            NSMutableSet<NSString*>* seen = [NSMutableSet setWithCapacity:actions.count];
            for (NSDictionary* action in actions) {
                if (built.count >= kMaxActions) break;
                NSString* action_id = [action[@"id"] description];
                NSString* label = [action[@"label"] description];
                if (action_id.length == 0 || label.length == 0) continue;
                if ([seen containsObject:action_id]) continue;
                [seen addObject:action_id];
                [built addObject:[NSUserNotificationAction actionWithIdentifier:action_id
                                                                          title:label]];
            }
            if (built.count > 0) notification.additionalActions = built;
            if (with_reply) {
                notification.hasReplyButton = YES;
                if (placeholder.length > 0) notification.responsePlaceholder = placeholder;
            }

            @synchronized(lock_token()) {
                if (g_notes == nil) g_notes = [NSMutableDictionary dictionary];
                g_notes[identifier] = notification;
            }
            // AppKit-facing delivery stays on the main queue; close and remove_all
            // post to the same queue so they run after this delivery.
            dispatch_async(dispatch_get_main_queue(), ^{
                [[NSUserNotificationCenter defaultUserNotificationCenter] deliverNotification:notification];
            });
            @synchronized(lock_token()) {
                return ++g_handle_seq;
            }
        } @catch (NSException* exception) {
            set_error(exception.reason ?: exception.name);
            return 0;
        }
    }
}

DEV_EXPORT int DevNotifyClose(const char* id_utf8) {
    @autoreleasepool {
        @try {
            if (id_utf8 == NULL) {
                set_error(@"empty id");
                return 1;
            }
            if (!require_bundle()) return 1;
            NSString* identifier = [NSString stringWithUTF8String:id_utf8];
            if (identifier.length == 0) {
                set_error(@"empty id");
                return 1;
            }
            NSUserNotification* notification = nil;
            @synchronized(lock_token()) {
                if (g_notes != nil) {
                    notification = g_notes[identifier];
                    [g_notes removeObjectForKey:identifier];
                }
            }
            if (notification != nil) {
                dispatch_async(dispatch_get_main_queue(), ^{
                    NSUserNotificationCenter* center = [NSUserNotificationCenter defaultUserNotificationCenter];
                    [center removeDeliveredNotification:notification];
                    [center removeScheduledNotification:notification];
                });
            }
            return 0;
        } @catch (NSException* exception) {
            set_error(exception.reason ?: exception.name);
            return 1;
        }
    }
}

DEV_EXPORT int DevNotifyRemoveAll(void) {
    @autoreleasepool {
        @try {
            if (!require_bundle()) return 1;
            NSArray<NSUserNotification*>* notes = nil;
            @synchronized(lock_token()) {
                notes = g_notes.allValues;
                [g_notes removeAllObjects];
            }
            if (notes.count > 0) {
                dispatch_async(dispatch_get_main_queue(), ^{
                    NSUserNotificationCenter* center = [NSUserNotificationCenter defaultUserNotificationCenter];
                    for (NSUserNotification* notification in notes) {
                        [center removeDeliveredNotification:notification];
                        [center removeScheduledNotification:notification];
                    }
                });
            }
            return 0;
        } @catch (NSException* exception) {
            set_error(exception.reason ?: exception.name);
            return 1;
        }
    }
}

/**
 * Restores the notification-center delegate captured at init and removes every
 * notification this shim delivered. Call when the host unloads the plugin so a
 * dangling delegate never receives a click.
 */
DEV_EXPORT int DevNotifyShutdown(void) {
    @autoreleasepool {
        @try {
            NSUserNotificationCenter* center = [NSUserNotificationCenter defaultUserNotificationCenter];
            NSArray<NSUserNotification*>* notes = nil;
            @synchronized(lock_token()) {
                // Idempotent: a second call must not clear the platform delegate
                // (g_prev_delegate is nil after the first restore).
                if (!g_initialized && !g_swizzled) return 0;
                if (g_swizzled && g_original_setDelegate != NULL) {
                    Method m = class_getInstanceMethod([NSUserNotificationCenter class], @selector(setDelegate:));
                    if (m != NULL) method_setImplementation(m, g_original_setDelegate);
                    g_swizzled = NO;
                }
                if (g_original_setDelegate != NULL && center != nil) {
                    ((void (*)(id, SEL, id))g_original_setDelegate)(center, @selector(setDelegate:), g_prev_delegate);
                }
                notes = g_notes.allValues;
                [g_notes removeAllObjects];
                [g_pending removeAllObjects];
                g_prev_delegate = nil;
                g_callback = NULL;
                g_user = NULL;
                g_initialized = NO;
            }
            // Queue removals behind any in-flight deliverNotification: block so a
            // notification that was already on the main queue cannot survive the
            // shutdown as a dead, unclickable banner.
            if (notes.count > 0 && center != nil) {
                dispatch_async(dispatch_get_main_queue(), ^{
                    NSUserNotificationCenter* c = [NSUserNotificationCenter defaultUserNotificationCenter];
                    for (NSUserNotification* n in notes) {
                        [c removeDeliveredNotification:n];
                        [c removeScheduledNotification:n];
                    }
                });
            }
            return 0;
        } @catch (NSException* exception) {
            set_error(exception.reason ?: exception.name);
            return 1;
        }
    }
}

DEV_EXPORT void DevNotifySetCallback(DevNotifyCallback callback, void* user) {
    @synchronized(lock_token()) {
        g_callback = callback;
        g_user = user;
    }
}

DEV_EXPORT int DevNotifyApiVersion(void) {
    return kApiVersion;
}

/**
 * Polling activation channel: "id\0action\0input\0".
 * Returns bytes written, 0 = empty (also returned for a NULL buffer or
 * capacity <= 0), -1 = buffer too small (event kept). Hosts must pass a
 * positive capacity.
 * Only used when no callback was registered through DevNotifySetCallback.
 */
DEV_EXPORT int DevNotifyPoll(char* buffer, int32_t capacity) {
    @autoreleasepool {
        @try {
            if (buffer == NULL || capacity <= 0) return 0;
            NSArray<NSString*>* item = nil;
            @synchronized(lock_token()) {
                if (g_pending.count == 0) return 0;
                item = g_pending.firstObject;
            }
            const char* identifier = item[0].UTF8String ?: "";
            const char* action = item[1].UTF8String ?: "";
            const char* input = item[2].UTF8String ?: "";
            size_t needed = strlen(identifier) + strlen(action) + strlen(input) + 3;
            if ((size_t)capacity < needed) return -1;
            size_t offset = 0;
            memcpy(buffer, identifier, strlen(identifier) + 1);
            offset += strlen(identifier) + 1;
            memcpy(buffer + offset, action, strlen(action) + 1);
            offset += strlen(action) + 1;
            memcpy(buffer + offset, input, strlen(input) + 1);
            @synchronized(lock_token()) {
                if (g_pending.firstObject == item) [g_pending removeObjectAtIndex:0];
            }
            return (int)needed;
        } @catch (NSException* exception) {
            set_error(exception.reason ?: exception.name);
            return 0;
        }
    }
}

DEV_EXPORT const char* DevNotifyLastError(void) {
    return g_last_error;
}
