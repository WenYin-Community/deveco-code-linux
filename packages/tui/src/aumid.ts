import { execFile } from "node:child_process"
import { existsSync } from "node:fs"
import { copyFile, mkdir } from "node:fs/promises"
import { win32 } from "node:path"
import { promisify } from "node:util"
import { resolveNotificationAsset } from "./notification-assets"
import { NOTIFIER_AUMID } from "./notify"

const pexecFile = promisify(execFile)

export type AumidRegistrationResult = "registered" | "skipped" | "failed"

type AumidExec = (cmd: string, args: string[], options?: { windowsHide?: boolean; timeout?: number }) => Promise<string>

type AumidCopy = (source: string, target: string) => Promise<void>

export interface AumidRegistrationDeps {
  platform?: () => string
  execPath?: string
  env?: NodeJS.ProcessEnv
  // null disables the icon.
  toastIconPath?: string | null
  execFile?: AumidExec
  exists?: (path: string) => boolean
  copyIcon?: AumidCopy
  log?: (detail: string) => void
}

const AUMID_DISPLAY_NAME = "DevEco Code TUI"
const AUMID_REGISTRY_KEY = `HKCU\\Software\\Classes\\AppUserModelId\\${NOTIFIER_AUMID}`

// Windows caches IconUri across upgrades. Keep a stable per-user copy separate from the IDE icon.
export function stableToastIconPath(env: NodeJS.ProcessEnv = process.env): string | undefined {
  if (!env.LOCALAPPDATA) return undefined
  return win32.normalize(win32.join(env.LOCALAPPDATA, "deveco", "tui-code.ico"))
}

// Leave Start Menu shortcuts owned by other installations untouched.
export async function ensureAumidRegistration(deps: AumidRegistrationDeps = {}): Promise<AumidRegistrationResult> {
  if ((deps.platform?.() ?? process.platform) !== "win32") return "skipped"

  const env = deps.env ?? process.env
  const log = deps.log ?? (() => {})
  const execPath = deps.execPath ?? process.execPath
  const exists = deps.exists ?? existsSync
  const copy: AumidCopy = deps.copyIcon ?? mirrorIcon
  const exec: AumidExec =
    deps.execFile ?? (async (cmd, args, options) => (await pexecFile(cmd, args, options)).stdout?.toString() ?? "")

  const skip = (reason: string): AumidRegistrationResult => {
    note(log, `result=skipped reason=${reason}`)
    return "skipped"
  }

  if (env.DEVECO_DISABLE_AUMID_REGISTRATION === "1" || env.DEVECO_DISABLE_AUMID_REGISTRATION === "true") {
    return skip("disabled")
  }
  // The IDE can move its bundled binary during an upgrade.
  if (env.DEVECO_RUNTIME_MODE === "deveco-studio") return skip("deveco-studio")
  // `bun dev` and other source runs have no stable executable to point at.
  if (win32.basename(execPath).toLowerCase() !== "deveco.exe") return skip("not-compiled")

  const source = deps.toastIconPath === undefined ? resolveNotificationAsset("deveco-code.ico") : deps.toastIconPath
  const ico = await mirrorStableIcon(source, stableToastIconPath(env), copy, exists)
  try {
    await writeIdentity(exec, ico)
  } catch (error) {
    note(log, `result=failed error="${summarize(execErrorDetail(error))}"`)
    return "failed"
  }
  note(log, `result=registered engine=registry${ico ? " icon=registered" : " icon=missing"}`)
  return "registered"
}

async function writeIdentity(exec: AumidExec, iconPath: string | null | undefined) {
  const setValue = (name: string, value: string) =>
    exec("reg", ["add", AUMID_REGISTRY_KEY, "/v", name, "/t", "REG_SZ", "/d", value, "/f"], {
      windowsHide: true,
      timeout: 5000,
    })
  await setValue("DisplayName", AUMID_DISPLAY_NAME)
  if (iconPath) await setValue("IconUri", iconPath)
}

// If refreshing the icon fails, prefer the existing stable copy over the versioned path.
async function mirrorStableIcon(
  source: string | null | undefined,
  stable: string | undefined,
  copy: AumidCopy,
  exists: (path: string) => boolean,
): Promise<string | null | undefined> {
  if (!source || !stable) return source
  if (win32.normalize(source).toLowerCase() === stable.toLowerCase()) return stable
  try {
    await copy(source, stable)
  } catch {
    // Keep whatever is already installed; the next successful start refreshes it.
  }
  return exists(stable) ? stable : source
}

async function mirrorIcon(source: string, target: string) {
  await mkdir(win32.dirname(target), { recursive: true })
  await copyFile(source, target)
}

function describeError(error: unknown) {
  return error instanceof Error ? error.message : String(error)
}

// Avoid execFile's error message because it includes the user's install path.
function execErrorDetail(error: unknown): string {
  if (error && typeof error === "object") {
    const hit = error as { stderr?: unknown; killed?: unknown; signal?: unknown; code?: unknown }
    if (typeof hit.stderr === "string" && hit.stderr.trim()) return hit.stderr
    if (hit.killed === true || typeof hit.signal === "string") return "process killed (timeout)"
    if (typeof hit.code === "number") return `exit ${hit.code}`
    if (typeof hit.code === "string") return hit.code
  }
  return describeError(error)
}

function summarize(text: string) {
  return text.replace(/\s+/g, " ").replaceAll('"', "'").trim().slice(0, 200)
}

function note(log: (detail: string) => void, detail: string) {
  try {
    log(detail)
  } catch {
    // Diagnostics must never affect notification delivery.
  }
}
