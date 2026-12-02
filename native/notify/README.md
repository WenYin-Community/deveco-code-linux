# native/notify

进程内桌面通知 shim 的**唯一来源**：源码、C ABI 契约、构建脚本和按平台编译的产物都放在这里，
IntelliJ 插件和 CLI/TUI 两条打包流水线都从这里取二进制。

```
native/notify/
├── include/notify_shim.h        # C ABI 契约（JNA 与 bun:ffi 都按它绑定）
├── win32/                       # C++/WinRT 实现 + build.cmd
├── darwin/                      # Objective-C 实现 + build.sh
└── prebuilt/                    # 提交进仓库的产物
    ├── win32-x64/notify_shim.dll
    ├── darwin/libnotify_shim.dylib
    └── SHA256SUMS
```

## 为什么产物要提交

- 两条流水线都要求**离线可重复**打包：插件 jar 必须自带原生库，CLI 平台包同样
- Windows 需要 MSVC + Windows SDK，macOS 需要 Xcode CLT，不是每台机器/CI 都有
- 仓库已有先例：ripgrep、sandbox addon 的二进制同样是随包分发

为避免"二进制与源码脱节"：

1. 源码、构建脚本与产物放在同一目录，改源码必须同时重新生成产物
2. 两个构建脚本都会断言关键属性（导出符号、macOS `minos`）
3. `prebuilt/SHA256SUMS` 记录当前产物哈希；重新构建后必须更新

## 消费方

| 消费方 | 取用方式 |
| --- | --- |
| IntelliJ 插件 | `processResources { from(rootProject.file("../../native/notify/prebuilt")) { into("native") } }`，运行时路径 `native/win32-x64/notify_shim.dll` / `native/darwin/libnotify_shim.dylib` |
| CLI / TUI | `packages/opencode/script/build.ts` 复制到 `dist/<package>/vendor/notifications/` |

## 构建

```bash
# macOS
cd darwin && ./build.sh

# Windows
cd win32 && build.cmd
```

Windows 产物由 **MSVC 14.51.36231 + Windows SDK 10.0.26100.0** 生成，`build.cmd`
会把实际使用的版本打印出来。工具链或 SDK 版本不同会改变代码生成，哈希随之变化，
这属于预期行为：请在 PR 里说明，不要只刷新 `SHA256SUMS`。

可复现性验证：在**相同工具链**下换机器或换安装目录重编，`certutil -hashfile
notify_shim.dll SHA256` 应与 `prebuilt/SHA256SUMS` 一致。`/d1trimfile` 是未文档化
开关，升级 MSVC 后请重跑一次（失效时编译器只会给 `D9002` 警告）。

## 校验

```bash
cd prebuilt && sha256sum -c SHA256SUMS   # macOS: shasum -a 256 -c SHA256SUMS
```

## ABI 现状

两个平台共享（ABI v2，CamelCase）：

| 符号 | 说明 |
| --- | --- |
| `DevNotifyApiVersion()` | 当前为 2；宿主加载后校验，破坏性变更才递增 |
| `DevNotifyInit` / `DevNotifyShow` / `DevNotifyClose` / `DevNotifyLastError` | 生命周期（两平台） |
| `DevNotifyShutdown`（macOS） | 恢复被捕获的平台 delegate、清空本 shim 的通知；宿主卸载插件时调用 |
| `DevNotifyAlertSetting()`（macOS） | legacy 后端没有该查询，固定返回 `-1`；Windows 对应 `DevNotifySetting()` |
| `DevNotifySettingsSnapshot(out, cap)`（macOS） | legacy 后端固定返回 `-1` |
| `DevNotifyShowEx`（Windows） | 同 `Show`，额外接受 Unix 时间戳到期时间（0 = 不到期） |

`prebuilt/libnotify_shim.dylib` 已按 v2 重编（142,544 字节，12 个导出）；宿主加载后校验
`DevNotifyApiVersion() == 2`，不匹配则拒绝使用。

平台差异（暂不统一，避免把 UI 逻辑推进原生）：

| 平台 | `show` 载荷 | 激活通道 |
| --- | --- | --- |
| Windows | toast XML + tag + 回调（或 `DevNotifyPoll` 返回 `arguments\0input\0`） | 回调 / 轮询 |
| macOS | JSON（id/title/body/actions/reply/placeholder/submit） | 回调；未注册回调时 `DevNotifyPoll` 返回 `id\0action\0input\0` |

macOS 侧使用旧式 `NSUserNotificationCenter`，并接管其 delegate：平台自己的系统通知
（测试/构建）也是旧式客户端，两者共用同一个通知中心，不会再触发 macOS 的
modern/legacy 混用拒绝。delegate 的接管、转发与 `DevNotifyShutdown` 见
`CHANGELOG.md` 的 2026-11-30 条目。

## 变更策略（尽量不动原生库）

原生库每次改动都要重编双平台、重新签名、重跑宿主回归，所以默认**不改**：

1. 原生只承担传输层：`init` / `show` / `close` / 激活回调。文案、按钮预算、转义、本地化、
   重试、回退、key 生成、关闭语义全部留在宿主（JVM / TS）。
2. ABI 只做增量：新增导出或 JSON 字段不视为破坏性变更；确实不兼容时才递增 `DevNotifyApiVersion()`，不做能力协商。
3. 加 `DevNotifyApiVersion()`，宿主加载后校验，避免旧库配新宿主。
4. 破坏性收敛（Windows 的 XML → 中性 JSON、补 `DevNotifyPoll`）只做一次，之后冻结。
5. 原生修复不单独发布：攒到下一次必须重编时一起做（例如 Windows 激活回调缺 `try/catch` 的修复）。
6. 产物哈希在**相同工具链**下只随源码变化：`/Brepro` 去掉时间戳，`/d1trimfile` 去掉构建机的 SDK、工具集与 checkout 路径。纯目录/打包调整必须保持二进制逐字节不变。
7. 每次原生改动更新 `CHANGELOG.md` 与 `prebuilt/SHA256SUMS`，并在两个平台各跑一次验收清单。

### 原生改动验收清单

- [ ] Windows：`win32/build.cmd` 编译成功，`dumpbin /exports` 含全部 `DevNotify*`
- [ ] macOS：`darwin/build.sh` 成功，`nm -gU` 含全部符号，双架构 `minos` 符合预期
- [ ] 宿主回归：`gradle test --tests "org.deveco.code.attention.*"` 全绿
- [ ] 打包校验：插件 jar 与 CLI `vendor/notifications/` 中的哈希与 `SHA256SUMS` 一致
- [ ] 真实投递：Windows 通知中心 / macOS 通知中心各验证一次（含点击与关闭）

## 日志与排障

IDE 插件写入 `idea.log`，TUI 写入 `<data>/log/deveco.log`。

- `attention gate event=DONE session=... project=... suppress=true viewing=false decision=deliver`
  每个提醒事件一行。`decision` 是 `deliver` 或 `skip:<reason>`；`viewing` 表示当时是否正在查看该会话。
- `attention delivery backend=winrt-shim ok=true event=done`
  投递结果；失败时带 `failure=notifications-disabled|toast-failed`。
- `attention watch ...` 只在 DEBUG 级输出（IDE：`Help > Diagnostic Tools > Debug Log Settings` 加
  `#org.deveco.code.attention`），包含 frame、选中编辑器、chat/attached session 等细节。

排查顺序：先看 `gate` 的 `suppress/viewing/decision`，再看 `delivery` 的 `result/failure`，最后才需要打开
`watch`。`viewing=true` 时没有 `attention target built` / `desktop notify` 说明抑制生效。

## 产物状态

- Windows 已于 2026-12-02 按 ABI v2 重编：`prebuilt/win32-x64/notify_shim.dll` 为 218,112 字节，
  8 个 `DevNotify*` 导出齐全（`DevNotifyApiVersion/Init/Show/ShowEx/Close/Poll/Setting/LastError`，
  `dumpbin /exports` 校验），`prebuilt/SHA256SUMS` 已同步。
- macOS 已于 2026-12-02 按 ABI v2 重编：`prebuilt/libnotify_shim.dylib` 为 142,544 字节，
  12 个 `DevNotify*` 导出，x86_64 + arm64 通用二进制，`minos` 11.0，`prebuilt/SHA256SUMS` 已同步。

## ABI 说明

两个平台目前共用 `DevNotify*` 命名约定，但 `show` 的载荷形状不同（Windows 收 toast XML 并支持
`DevNotifyPoll`；macOS 收 JSON 并通过回调回传激活）。CLI/TUI 要复用同一套 TypeScript 绑定时，
需要先把 ABI 收敛为中性 JSON + 轮询队列，这项改动不在本目录的整理范围内。
