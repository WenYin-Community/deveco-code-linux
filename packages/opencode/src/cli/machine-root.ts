import path from "path"
import os from "os"

/**
 * 物理机级共享根（per OS user）。
 *
 * 同一台机器上 IDE 插件、CLI/TUI、安装脚本必须解析到同一个目录，用来放各产品形态间
 * 共享的状态（install id、required 协议接受记录等）。
 *
 * 解析顺序逐条对齐安装器（install 的 telemetry_init / install.ps1 的 DataHome）：
 *   1. `DEVECO_SHARED_ROOT`：只给本仓库测试与调试用，把共享根钉到临时目录；
 *   2. `XDG_DATA_HOME`（只认绝对路径，XDG 规范要求忽略相对值）→ `<XDG_DATA_HOME>/deveco`；
 *      已知有意分歧：安装脚本直接取用 `$XDG_DATA_HOME`（含相对值），所以用户显式设相对路径时
 *      安装器与运行时会各写一份 install id；正常的绝对路径不受影响。
 *   3. `DEVECO_TEST_HOME` 或 `os.homedir()` → `~/.local/share/deveco`。
 *
 * 注意 win32 **也**是 `~/.local/share/deveco`：install.ps1 的
 * `$DataHome = if ($env:XDG_DATA_HOME) { $env:XDG_DATA_HOME } else { Join-Path $env:USERPROFILE ".local\share" }`，
 * 并不使用 `%LOCALAPPDATA%`。用 LOCALAPPDATA 会让 win32 上运行时与安装器各写一份 install id。
 *
 * 刻意不使用 @opencode-ai/core 的 Global.Path：那里会随 storageRoot（IDE 注入）
 * 和 XDG_* 变化，IDE 与 TUI 会各存一份。
 */
export function machineRoot() {
  const override = process.env.DEVECO_SHARED_ROOT?.trim()
  if (override) return path.resolve(override)
  const dataHome = process.env.XDG_DATA_HOME?.trim()
  if (dataHome && path.isAbsolute(dataHome)) return path.join(dataHome, "deveco")
  const home = process.env.DEVECO_TEST_HOME ?? os.homedir()
  return path.join(home, ".local", "share", "deveco")
}
