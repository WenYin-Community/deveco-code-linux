/*
 * DevNotify* — in-process desktop notification shim (Windows + macOS).
 *
 * Both platforms expose the same lifecycle (init / show / close / last_error)
 * and report activations through a plain C function pointer, so no helper
 * process, socket or payload file is involved.
 *
 * The show payload differs by platform for now:
 *   Windows  DevNotifyShow(toast_xml, tag, callback, user) + DevNotifyPoll
 *   macOS    DevNotifyShow(json)                            + callback
 * Converging the two onto the JSON payload plus a poll queue is the next step
 * before the CLI/TUI binds this ABI through bun:ffi.
 *
 * Threading contract: every entry point may be called from any thread. The
 * activation callback runs on a native thread (the WinRT thread pool on Windows;
 * the legacy NSUserNotificationCenter delegate on the macOS main thread): hosts
 * must hand the work to their own thread, and the strings are only valid for the
 * duration of the call.
 *
 * Error contract: no entry point may raise or abort the host. Failures are
 * reported through the return value and DevNotifyLastError().
 */
#ifndef DEVECO_NOTIFY_SHIM_H
#define DEVECO_NOTIFY_SHIM_H

/* ABI v2: both platforms use the CamelCase exports below. */

#ifdef _WIN32
#define DEV_NOTIFY_API_VERSION 2
#include <stdint.h>

typedef void (*DevNotifyCallback)(char const *argumentsUtf8, char const *inputUtf8, void *user);

/* Additive surface: read once after loading. */
int DevNotifyApiVersion(void);

/* 0 = ok, non-zero = WinRT is unavailable; callers must fall back. */
int DevNotifyInit(char const *aumidUtf8);

/* >0 = handle, 0 = failure. tag identifies the toast for close/History. */
int64_t DevNotifyShow(char const *toastXmlUtf8, char const *tagUtf8, DevNotifyCallback callback, void *user);

/* Same as DevNotifyShow, plus an absolute expiry (Unix seconds, 0 = none).
 * A toast past its expiry is removed from the Action Center. */
int64_t DevNotifyShowEx(char const *toastXmlUtf8,
                        char const *tagUtf8,
                        DevNotifyCallback callback,
                        void *user,
                        int64_t expirationUnixSeconds);

/* Revokes the activation handler and removes the toast from the Action Center. */
int DevNotifyClose(int64_t handle);

/* Queued activations for hosts that cannot receive a cross-thread callback.
 * Format: "arguments\0input\0"; returns bytes written, 0 = empty,
 * -1 = buffer too small (the event is kept). */
int32_t DevNotifyPoll(char *buffer, int32_t capacity);

/* NotificationSetting for the AUMID, read once during init: -1 unknown,
 * 0 Enabled, 1..4 disabled. Show() succeeds even when Windows suppresses the
 * toast, so hosts check this before claiming delivery. */
int DevNotifySetting(void);

char const *DevNotifyLastError(void);

#elif defined(__APPLE__)
#define DEV_NOTIFY_API_VERSION 2

typedef void (*DevNotifyCallback)(char const *idUtf8, char const *actionUtf8, char const *inputUtf8, void *user);

/* Additive surface: read once after loading. */
int DevNotifyApiVersion(void);

/* 0 = ok, 1 = environment unsupported. Idempotent. The macOS backend is the
 * legacy NSUserNotificationCenter; it asks for no explicit authorization. Only a
 * real .app bundle is supported. */
int DevNotifyInit(char const *appNameUtf8);

/* Legacy backend: notification settings are not exposed; always -1. */
int DevNotifyAuthorizationStatus(void);

/* Legacy backend: notification settings are not exposed; always -1. */
int DevNotifyAlertSetting(void);

/* Legacy backend: notification settings are not exposed; always -1. */
int DevNotifySettingsSnapshot(int32_t *out, int32_t capacity);

/* >0 = submitted (monotonic handle), 0 = failure.
 * json: {"id","title","body","actions":[{"id","label","destructive"}],
 *        "reply","placeholder","submit"}
 */
long DevNotifyShow(char const *jsonUtf8);

/* Removes the delivered/pending notification with this identifier. */
int DevNotifyClose(char const *idUtf8);

/* Removes every notification owned by the host bundle; hosts should prefer close. */
int DevNotifyRemoveAll(void);

/* Restores the notification-center delegate captured at init and removes every
 * notification this shim delivered. Call when the host unloads the plugin. */
int DevNotifyShutdown(void);

void DevNotifySetCallback(DevNotifyCallback callback, void *user);

/* Queued activations when no callback is registered.
 * Format: "id\0action\0input\0"; returns bytes written, 0 = empty
 * (also returned for a NULL buffer or capacity <= 0), -1 = buffer too small
 * (the event is kept). Hosts must pass a positive capacity. */
int DevNotifyPoll(char *buffer, int32_t capacity);

char const *DevNotifyLastError(void);

#endif

#endif /* DEVECO_NOTIFY_SHIM_H */
