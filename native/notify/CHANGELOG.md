# Changelog — notification shim

原生库的 ABI 与产物变更记录。非重编改动（目录、打包路径）也要记，便于确认二进制是否变化。

## 2026-12-02（ABI v2：CamelCase 导出）

- Windows/macOS 源码导出统一改为 `DevNotify*`，`DEV_NOTIFY_API_VERSION = 2`；宿主 JNA / bun:ffi 绑定同步。
- Windows DLL 重编：218,112 字节，8 个导出，`prebuilt/SHA256SUMS` 已更新；`build.cmd` 导出校验改为 `DevNotify*`。
- CodeCheck 修复：删除注释代码、拆分 `ShowImpl`、`sprintf_s` / `memcpy_s`、统一 Allman 与指针格式、`OAT.xml` 放行 `*.dll|*.dylib`。
- 头文件修正 `DevNotifySettings_snapshot` 的拼写为实际导出名 `DevNotifySettingsSnapshot`；README 的导出名与产物状态同步。
- macOS dylib 已按 v2 源码重编：142,544 字节，12 个 `DevNotify*` 导出，`DevNotifyApiVersion()` 返回 2，
  `prebuilt/SHA256SUMS` 已更新；不再包含 `dev_notify_capabilities`。

## 2026-12-02（删除能力位）

- 删除 `dev_notify_capabilities()` 导出与 `DEV_NOTIFY_CAP_*` 位定义。宿主与 shim 始终由同一
  仓库、同一版本打包，没有需要协商的独立升级面；兼容性只由 `dev_notify_api_version()` 负责。
- 宿主（IDE 插件）不再按能力隐藏权限按钮；移除 `ToastSink.capabilities()`、相关常量与测试。
- TUI 的 `packages/tui/src/notify-shim.ts`（独立 PR）仍声明该符号，需在下次原生重建前同步移除；
  当前 `prebuilt/` 仍导出它，所以现有 TUI 不受影响。
- `dev_notify_api_version()` 保持 1：该 ABI 尚未作为独立制品发布，宿主不会加载不匹配的 shim。
- `build.cmd` / `build.sh` 的导出校验已同步。`prebuilt/` 二进制在下一次原生重建前仍导出该符号，
  但已无调用方，无行为影响；重建时按新源码消失。

## 2026-11-30（macOS 改用 legacy NSUserNotification）

- 背景：插件 shim 用 `UNUserNotificationCenter` 以 IDE 的 bundle id 注册了现代客户端，
  IntelliJ 平台的测试/构建通知走 `NSUserNotificationCenter`（旧式客户端）。macOS 不允许
  同一个 App 混用两者（`Legacy client ... connecting to modern client.`），旧式投递被拒
  （`Denying message 3 ...`），只能靠重置系统通知临时恢复。
- shim 的 macOS 后端改为 `NSUserNotificationCenter`：通知对象直接携带按钮、回复输入，
  激活类型映射回原 action id；`g_notes` 账本按 identifier 精确关闭，不再调用
  `removeAllDeliveredNotifications`。
- shim 常驻 `NSUserNotificationCenter.delegate`，并 swizzle `-[NSUserNotificationCenter setDelegate:]`：
  平台设置自己的 delegate 时被捕获，shim 继续持有并把不属于自己的激活转发回去。
  新增 `dev_notify_shutdown`（第 13 个导出）：插件卸载时恢复 delegate、清理本 shim 的通知。
- 能力变化：移除 `AUTH_STATUS` / `ALERT_SETTING` / `SETTINGS_SNAPSHOT` 能力位；
  `dev_notify_authorization_status` / `dev_notify_alert_setting` / `dev_notify_settings_snapshot`
  保留导出以兼容旧宿主，但固定返回 `-1`。`dev_notify_capabilities` =
  `ACTIONS | REPLY | POLL | CLOSE`。
- 插件侧：`MacToastNotifier` 删除授权/设置查询与重试分支，`close()` 调用 `dev_notify_shutdown`。
- 产物重编：`libnotify_shim.dylib` 142,672 字节（arm64 + x86_64，minos 11.0，13 个导出），
  `prebuilt/SHA256SUMS` 已同步。
- 已知取舍：旧 API 自 macOS 11 起废弃；平台在 IDE 激活时仍会
  `removeAllDeliveredNotifications`，shim 通知也会被一起清掉。

## 2026-11-28（能力位：EXPIRY 移到 bit 7）

- `DEV_NOTIFY_CAP_EXPIRY` 由 `1 << 5` 改为 `1 << 7`。bit 5 在 Windows 上表示过期、在 macOS 上表示
  `alert_setting`，同一 bit 两种含义会让共享能力表的调用方误读；共享 header、Windows 实现和 TUI
  绑定（`packages/tui/src/notify-shim.ts`）同步修改。
- 仅 Windows 需要重编（实现里有自己的常量副本）：产物 217,088 字节，工具集 14.51.36231、
  SDK 10.0.26100.0，`prebuilt/SHA256SUMS` 已更新。macOS dylib 不涉及 EXPIRY，字节不变。

## 2026-11-28（macOS 去掉 osascript 回退）

- 插件不再通过 osascript 投递 macOS 通知：dylib 加载失败、用户拒绝授权或投递失败时，
  只记录日志并跳过（会话列表的未读标记仍保留），避免用终端身份绕过用户的系统设置。
- 删除 `MacOsascriptNotifier` 与 `toastBackend` 字段；Windows 与 macOS 都不再提供通知后端
  切换（Windows 的 `powershell` 回退也已移除）。

## 2026-11-28（macOS 诊断快照）

- macOS 新增 `dev_notify_settings_snapshot(int32_t* out, int32_t capacity)`（10 个值，能力位
  `SETTINGS_SNAPSHOT`），用于一次性打印 `authorizationStatus / notificationCenterSetting /
  lockScreenSetting / alertSetting / soundSetting / badgeSetting / showPreviewsSetting /
  scheduledDeliverySetting / alertStyle / timeSensitiveSetting`。
- 宿主每次投递记录该快照，配合 `alertSetting` 可区分"摘要延后 / 通知中心关闭 / 样式问题"。
  macOS 26 上取消"在桌面显示"会把 `alertStyle` 置为 `None`（`alertSetting` 仍为 2），
  宿主据此把该次投递标记为 `visibility=center-only`：**照常投递**（通知仍进通知中心），
  只是不弹横幅，也不回退 osascript。这纠正了此前"桌面开关不可读"的判断。
- 产物重编：`libnotify_shim.dylib` 143,296 → 145,248 字节，`SHA256SUMS` 已随构建更新。

## 2026-11-28（macOS #1627）

- macOS 新增 `dev_notify_alert_setting()`（返回 `UNNotificationSetting`：0/1/2/-1），
  并加入 `ALERT_SETTING` 能力位；`build.sh` 的符号断言同步到 11 个。
- 插件侧：投递前读取该值，`disabled/notSupported` 时记录
  `reason=alerts-disabled` 并回退 osascript，避免"授权已开但提醒被关"时
  日志谎报成功、用户什么也收不到。
- 产物重编：`libnotify_shim.dylib` 143,088 → 143,296 字节，`prebuilt/SHA256SUMS` 已更新。

## 2026-11-28

- Windows：移除 PowerShell/pwsh 兜底投递。TUI 和 IDE 插件只走 `notify_shim.dll`；shim
  缺失、加载失败或拒绝 toast 时直接记录 `toast-failed`，不再拉起 shell。相关文档、
  日志和测试同步更新。
- Windows：`dev_notify_close` 改用带 AUMID 的 `History().Remove(tag, group, aumid)`。
  无参 `History()` 的作用域是进程 AUMID，而 toast 是用 `CreateToastNotifier(g_aumid)` 发出的：
  原调用抛 `0x80070490`（找不到元素）后被 `catch (...)` 吞掉，于是"在 IDE/TUI 内回答"后
  操作中心仍留下带死 requestId 的按钮。已在注册了应用标识的机器上用真实 toast
  验证（show 后 6→7，close 后 7→6，`Tag` 消失）。
- Windows：关闭失败不再静默——`hresult_error` 写入 `dev_notify_last_error()`，其余异常写入固定文案。
- Windows：`dev_notify_setting()` 改为**实时查询**（`CreateToastNotifier(aumid).Setting()`），
  不再返回 init 时的一次性快照；`ShowImpl` 每次投递也会顺带刷新缓存，供没有 WinRT apartment
  的宿主线程（IDE 的 EDT）读取。此前注释与测试都声称"每次通知重读、无需重启即可恢复"，
  但生产路径从未重读过：运行中重新开启通知会一直卡在无按钮的 PowerShell 兜底。
- Windows 产物重编：`notify_shim.dll` 为 217,088 字节，9 个导出，`prebuilt/SHA256SUMS` 已更新。

## 2026-11-27

- 整理：源码与产物统一到 `native/notify/{win32,darwin,prebuilt}`，插件与 CLI 两条流水线共用同一份二进制。
- 迁移后 Windows 产物于 2026-11-27 重编：`notify_shim.dll` 为 209,408 字节（`/Brepro`），
  8 个 `dev_notify_*` 导出已用 `dumpbin /exports` 校验，`prebuilt/SHA256SUMS` 同步更新；
  macOS 产物未重编。
- Windows：激活回调补 `try/catch`（`hresult_error` / `...`），异常降级为丢弃一次激活，不再 terminate 宿主。
- Windows：新增 `dev_notify_api_version()` / `dev_notify_capabilities()`。
- Windows：改用 `/d1trimfile` 重编（源码未变），去掉嵌入的 SDK、工具集与 checkout
  完整路径；产物 209,408 字节，导出与 `SHA256SUMS` 已同步，同机重复构建哈希一致。
- Windows：新增 `dev_notify_show_ex`（Unix 到期时间）与 `EXPIRY` 能力位，TUI 的
  `attention.timeout` 因此在默认 shim 路径生效。
- Windows：`Show()` 抛异常时先擦除 `g_entries` 条目，避免宿主拿不到 id 时永久泄漏；
  `g_error` 加锁写入，`dev_notify_last_error()` 返回线程本地副本，消除跨线程读写竞争。
- Windows 产物重编：214,528 字节，9 个导出，`SHA256SUMS` 已更新（同机两次构建哈希一致）。
- Windows：句柄序列 `g_next` 与 AUMID 读取纳入互斥锁，供 bun:ffi 多线程宿主使用。
- macOS（已重编）：新增 `dev_notify_api_version()` / `dev_notify_capabilities()`；
  新增 `dev_notify_poll`（未注册回调时入队，格式 `id\0action\0input\0`）；
  `require_bundle()` 收紧为必须位于真实 `.app`（防止裸二进制 + 旁置 `Info.plist` 触发 abort）。
