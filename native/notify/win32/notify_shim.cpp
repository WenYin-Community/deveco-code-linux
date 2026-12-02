// DevEco Code in-process toast shim (option A).
//
// Shows a ToastNotification from the host process and reports activation
// (button arguments + typed input) back through a C callback, so no COM
// LocalServer, no helper exe and no IPC are involved.
//
// C ABI on purpose: the host can be JVM (JNA), Node (koffi / N-API) or anything
// that can dlopen. All strings are UTF-8. The exported C ABI is documented in
// include/notify_shim.h.
//
// callback(argumentsUtf8, inputUtf8, user) is invoked on a WinRT thread from
// the shell's activation path. It must not block; copy the strings and return.
//
// Lifetime rule (this is the whole point of the shim): the entry stays in the
// map until DevNotifyClose, i.e. until the host has handled the activation or
// timed out. Dropping it earlier means the toast stays on screen but clicks go
// nowhere - the silent-failure mode described in the option A review.

#include <windows.h>

#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.Data.Xml.Dom.h>
#include <winrt/Windows.UI.Notifications.h>

#include <atomic>
#include <cstdint>
#include <cstring>
#include <ctime>
#include <deque>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>

// <roapi.h> is intentionally not included: it declares a global `Windows`
// namespace that collides with winrt::Windows. winrt::init_apartment covers
// RoInitialize for our purposes.
using namespace winrt;
using namespace winrt::Windows::Foundation;
using namespace winrt::Windows::Foundation::Collections;
using namespace winrt::Windows::Data::Xml::Dom;
using namespace winrt::Windows::UI::Notifications;

namespace {

using DevNotifyCallback = void (*)(char const *argumentsUtf8, char const *inputUtf8, void *user);

// Keep in sync with include/notify_shim.h.
constexpr int DEV_NOTIFY_API_VERSION = 2;

struct Entry {
    ToastNotification toast{nullptr};
    event_token token{};
    DevNotifyCallback callback{nullptr};
    void *user{nullptr};
    // Needed by close(): revoking the handler alone leaves the banner in the
    // Action Center with buttons that now post a dead id.
    std::wstring tag;
};

std::mutex g_mutex;
std::unordered_map<int64_t, std::shared_ptr<Entry>> g_entries;
// Activations for callers that poll instead of taking a callback (the TUI's
// Bun FFI cannot safely run a JS callback on a WinRT thread pool thread).
std::deque<std::pair<std::string, std::string>> g_pending;
// NotificationSetting for the AUMID: -1 unknown, 0 Enabled, 1..4 disabled
// (application/user/policy/manifest). Last observed value: DevNotifyInit and
// every show refresh it, and DevNotifySetting() re-queries when it can, so a
// user toggling the app's notifications recovers without a host restart.
std::atomic<int32_t> g_setting{-1};
int64_t g_next = 1;
std::wstring g_aumid;
// Guarded by g_errorMutex: show/init write it from the calling thread while a
// WinRT activation can report its own error on a pool thread. last_error()
// returns a thread-local copy so the pointer cannot be invalidated by a
// concurrent write while the host is reading it.
std::mutex g_errorMutex;
std::string g_error;

std::string ToUtf8(std::wstring_view value)
{
    if (value.empty()) {
        return {};
    }
    int size =
        WideCharToMultiByte(CP_UTF8, 0, value.data(), static_cast<int>(value.size()), nullptr, 0, nullptr, nullptr);
    std::string out(static_cast<size_t>(size), '\0');
    WideCharToMultiByte(CP_UTF8, 0, value.data(), static_cast<int>(value.size()), out.data(), size, nullptr, nullptr);
    return out;
}

std::wstring FromUtf8(std::string_view value)
{
    if (value.empty()) {
        return {};
    }
    int size = MultiByteToWideChar(CP_UTF8, 0, value.data(), static_cast<int>(value.size()), nullptr, 0);
    std::wstring out(static_cast<size_t>(size), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, value.data(), static_cast<int>(value.size()), out.data(), size);
    return out;
}

void SetError(hresult_error const &error)
{
    auto text = ToUtf8(error.message().c_str()) + " (0x" + [&] {
        char buffer[16];
        int written = sprintf_s(buffer, sizeof(buffer), "%08X", static_cast<unsigned>(error.code()));
        return written > 0 ? std::string{buffer, static_cast<size_t>(written)} : std::string{};
    }() + ")";
    std::lock_guard lock{g_errorMutex};
    g_error = std::move(text);
}

void SetErrorText(char const *text)
{
    std::lock_guard lock{g_errorMutex};
    g_error = text ? text : "";
}

void ClearError()
{
    std::lock_guard lock{g_errorMutex};
    g_error.clear();
}

// The copy lives until the host copies it; the next call on this thread
// replaces it, which is the documented "valid during the call" contract.
char const *CurrentError()
{
    thread_local std::string copy;
    {
        std::lock_guard lock{g_errorMutex};
        copy = g_error;
    }
    return copy.c_str();
}

} // namespace

extern "C" __declspec(dllexport) int DevNotifyInit(char const *aumidUtf8)
{
    try {
        std::lock_guard lock{g_mutex};
        g_aumid = FromUtf8(aumidUtf8 ? aumidUtf8 : "");
        // The host may have called RoInitialize already, or may be STA.
        // Either way activation is delivered on a WinRT thread, so a failed
        // apartment init is not fatal for this shim.
        try {
            winrt::init_apartment(winrt::apartment_type::multi_threaded);
        } catch (hresult_error const &) {
            // The host may already be in an apartment; activation still
            // arrives on a WinRT thread, so this failure is not fatal.
        }
        // Show() succeeds even when Windows suppresses the toast; the setting is
        // the only way to report "notifications disabled" instead of lying.
        try {
            auto notifier = ToastNotificationManager::CreateToastNotifier(hstring{g_aumid});
            g_setting.store(static_cast<int32_t>(notifier.Setting()));
        } catch (...) {
            g_setting.store(-1);
        }
        ClearError();
        return 0;
    } catch (hresult_error const &error) {
        SetError(error);
        return 1;
    } catch (...) {
        SetErrorText("unknown error in DevNotifyInit");
        return 1;
    }
}

namespace {

// expiry == 0 means no expiry. Failures are reported through the return value
// and DevNotifyLastError(); nothing escapes this function.
int64_t NextId()
{
    std::lock_guard lock{g_mutex};
    return g_next++;
}

std::shared_ptr<Entry> FindEntry(int64_t id)
{
    std::lock_guard lock{g_mutex};
    auto found = g_entries.find(id);
    return found == g_entries.end() ? nullptr : found->second;
}

void QueueActivation(std::string const &arguments, std::string const &text)
{
    std::lock_guard lock{g_mutex};
    g_pending.emplace_back(arguments, text);
}

std::pair<std::string, std::string> ReadActivation(IInspectable const &args)
{
    std::pair<std::string, std::string> result;
    if (auto basic = args.try_as<IToastActivatedEventArgs>()) {
        result.first = ToUtf8(basic.Arguments().c_str());
    }
    if (auto withInput = args.try_as<IToastActivatedEventArgs2>()) {
        auto value = withInput.UserInput().TryLookup(L"input");
        if (auto property = value.try_as<IPropertyValue>()) {
            result.second = ToUtf8(property.GetString().c_str());
        }
    }
    return result;
}

void HandleActivation(int64_t id, IInspectable const &args)
{
    // Runs on a WinRT thread, outside ShowImpl's try/catch: an escaping
    // exception would terminate the host process.
    try {
        auto entry = FindEntry(id);
        if (!entry) {
            return;
        }
        auto activation = ReadActivation(args);
        if (entry->callback) {
            entry->callback(activation.first.c_str(), activation.second.c_str(), entry->user);
            return;
        }
        QueueActivation(activation.first, activation.second);
    } catch (hresult_error const &error) {
        SetError(error);
    } catch (...) {
        SetErrorText("unknown error in toast activation");
    }
}

ToastNotification BuildToast(char const *xmlUtf8, char const *tagUtf8, int64_t expirationUnixSeconds)
{
    XmlDocument document;
    document.LoadXml(FromUtf8(xmlUtf8 ? xmlUtf8 : ""));
    ToastNotification toast{document};
    // Tag + Group live on the object, not in the XML; without a unique tag
    // concurrent permission toasts would replace each other.
    toast.Tag(FromUtf8(tagUtf8 ? tagUtf8 : ""));
    toast.Group(L"deveco");
    if (expirationUnixSeconds > 0) {
        // Windows.Foundation.DateTime counts 100 ns intervals since
        // 1601-01-01; the ABI takes Unix seconds.
        toast.ExpirationTime(winrt::clock::from_time_t(static_cast<time_t>(expirationUnixSeconds)));
    }
    return toast;
}

int64_t InstallToast(ToastNotification const &toast, DevNotifyCallback callback, void *user, char const *tagUtf8)
{
    auto entry = std::make_shared<Entry>();
    entry->callback = callback;
    entry->user = user;
    entry->toast = toast;
    entry->tag = FromUtf8(tagUtf8 ? tagUtf8 : "");
    auto id = NextId();
    // Capture only the id: capturing the shared_ptr would create a cycle
    // (entry -> toast -> handler -> entry) that close() could not break.
    entry->token =
        toast.Activated([id](ToastNotification const &, IInspectable const &args) { HandleActivation(id, args); });
    std::lock_guard lock{g_mutex};
    g_entries[id] = entry;
    return id;
}

std::wstring ReadAumid()
{
    std::lock_guard lock{g_mutex};
    return g_aumid;
}

void RefreshSetting(ToastNotifier const &notifier)
{
    try {
        g_setting.store(static_cast<int32_t>(notifier.Setting()));
    } catch (...) {
        // Keep the last observed value: a settings query failure must not
        // turn an otherwise valid delivery into a failed one.
    }
}

void ShowToast(ToastNotification const &toast)
{
    auto aumid = ReadAumid();
    auto notifier = ToastNotificationManager::CreateToastNotifier(hstring{aumid});
    // Keep the cached setting fresh from a thread that is known to have a
    // WinRT apartment. Hosts read the setting before showing (and may run
    // that read on a thread without one), so this is what makes a re-enable
    // take effect after at most one extra notification instead of a restart.
    RefreshSetting(notifier);
    notifier.Show(toast);
}

int64_t ShowImpl(
    char const *xmlUtf8, char const *tagUtf8, DevNotifyCallback callback, void *user, int64_t expirationUnixSeconds)
{
    int64_t id = 0;
    try {
        auto toast = BuildToast(xmlUtf8, tagUtf8, expirationUnixSeconds);
        id = InstallToast(toast, callback, user, tagUtf8);
        ShowToast(toast);
        return id;
    } catch (hresult_error const &error) {
        SetError(error);
    } catch (...) {
        SetErrorText("unknown error in DevNotifyShow");
    }
    if (id != 0) {
        // The host only learns this id on success, so an entry left behind can
        // never be closed: it leaks the toast and its handler for the lifetime
        // of the process.
        std::lock_guard lock{g_mutex};
        g_entries.erase(id);
    }
    return 0;
}

} // namespace

extern "C" __declspec(dllexport) int64_t DevNotifyShow(char const *xmlUtf8,
                                                       char const *tagUtf8,
                                                       DevNotifyCallback callback,
                                                       void *user)
{
    return ShowImpl(xmlUtf8, tagUtf8, callback, user, 0);
}

extern "C" __declspec(dllexport) int64_t DevNotifyShowEx(
    char const *xmlUtf8, char const *tagUtf8, DevNotifyCallback callback, void *user, int64_t expirationUnixSeconds)
{
    return ShowImpl(xmlUtf8, tagUtf8, callback, user, expirationUnixSeconds);
}

extern "C" __declspec(dllexport) int DevNotifyClose(int64_t id)
{
    std::shared_ptr<Entry> entry;
    std::wstring aumid;
    {
        std::lock_guard lock{g_mutex};
        auto found = g_entries.find(id);
        if (found == g_entries.end()) {
            return 1;
        }
        entry = found->second;
        // Copied under the same lock init() writes it with: the host may close
        // from a different thread than the one that initialized the shim.
        aumid = g_aumid;
        g_entries.erase(found);
    }
    try {
        if (entry->toast && entry->token.value != 0) {
            entry->toast.Activated(entry->token);
        }
        // Drop the Action Center entry as well: otherwise an answered permission
        // keeps offering buttons that now post a dead request id.
        //
        // The parameterless History() is scoped to the *process* AUMID, not the
        // AUMID the toast was created with, so it throws 0x80070490 (Element not
        // found) and leaves the entry in place. The app-id overload is what the
        // Microsoft desktop-toasts sample uses in the same situation (no
        // SetCurrentProcessExplicitAppUserModelID); verified against the
        // registered AUMID with a real toast.
        if (!entry->tag.empty() && !aumid.empty()) {
            ToastNotificationManager::History().Remove(hstring{entry->tag}, hstring{L"deveco"}, hstring{aumid});
        }
    } catch (hresult_error const &error) {
        // Surface it: a silent failure here leaves dead buttons in the Action
        // Center and is otherwise undiagnosable from deveco.log.
        SetError(error);
    } catch (...) {
        SetErrorText("DevNotifyClose failed");
    }
    return 0;
}

/**
 * Polling variant of the activation callback: writes `arguments\0input\0` into
 * the caller's buffer and returns the byte count, 0 when nothing is pending, or
 * -1 when the buffer is too small. An event is dropped only after a successful
 * copy, so a short buffer does not lose it.
 */
extern "C" __declspec(dllexport) int32_t DevNotifyPoll(char *buffer, int32_t capacity)
{
    std::lock_guard lock{g_mutex};
    if (g_pending.empty()) {
        return 0;
    }
    auto const &item = g_pending.front();
    size_t needed = item.first.size() + 1 + item.second.size() + 1;
    if (!buffer || capacity <= 0 || static_cast<size_t>(capacity) < needed) {
        return -1;
    }
    if (memcpy_s(buffer, static_cast<size_t>(capacity), item.first.c_str(), item.first.size() + 1) != 0) {
        return -1;
    }
    auto offset = item.first.size() + 1;
    auto remaining = static_cast<size_t>(capacity) - offset;
    if (memcpy_s(buffer + offset, remaining, item.second.c_str(), item.second.size() + 1) != 0) {
        return -1;
    }
    g_pending.pop_front();
    return static_cast<int32_t>(needed);
}

// Additive ABI surface: hosts read this once after loading to reject a binary
// built for another ABI before calling any other symbol.
extern "C" __declspec(dllexport) int DevNotifyApiVersion()
{
    return DEV_NOTIFY_API_VERSION;
}

// NotificationSetting for the AUMID: -1 unknown, 0 Enabled, 1..4 disabled
// (application/user/policy/manifest). Show() lies when notifications are off.
// Re-queried instead of returning the init-time snapshot: the host re-reads it
// for every notification, so re-enabling the app's notifications must recover
// without an IDE restart (and disabling them must start being respected). The
// query needs a WinRT apartment; a host thread without one gets the last value
// observed by init/show instead of a hard failure.
extern "C" __declspec(dllexport) int DevNotifySetting()
{
    std::wstring aumid;
    {
        std::lock_guard lock{g_mutex};
        aumid = g_aumid;
    }
    if (aumid.empty()) {
        return g_setting.load();
    }
    try {
        // No-op on a thread that already has an apartment; a failed attempt
        // (e.g. the host's STA UI thread) leaves the cached value in place.
        winrt::init_apartment(winrt::apartment_type::multi_threaded);
    } catch (hresult_error const &) {
        // The host may already be in an apartment; fall back to the last
        // observed value instead of failing the query.
    }
    try {
        auto setting = static_cast<int32_t>(ToastNotificationManager::CreateToastNotifier(hstring{aumid}).Setting());
        g_setting.store(setting);
        return setting;
    } catch (hresult_error const &error) {
        SetError(error);
    } catch (...) {
        SetErrorText("DevNotifySetting failed");
    }
    return g_setting.load();
}

extern "C" __declspec(dllexport) char const *DevNotifyLastError()
{
    return CurrentError();
}
