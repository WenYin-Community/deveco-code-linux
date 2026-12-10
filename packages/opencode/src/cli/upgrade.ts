import { Config } from "@/config/config"
import { AppRuntime } from "@/effect/app-runtime"
import { Flag } from "@opencode-ai/core/flag/flag"
import { Installation } from "@/installation"
import { InstallationChannel, InstallationVersion } from "@opencode-ai/core/installation/version"
import * as prompts from "@clack/prompts"
import { errorMessage } from "@/util/error"
import { t } from "@/cli/i18n"
import { UI } from "@/cli/ui"
import path from "path"
import fs from "fs"
import { Global } from "@opencode-ai/core/global"
import { Flock } from "@opencode-ai/core/util/flock"
import { renameWithRetry } from "@opencode-ai/core/util/retry"
import { Filesystem } from "@/util/filesystem"
import { GlobalBus } from "@/bus/global"
import semver from "semver"

export type UpgradeDecision = "skip" | "upgrade" | "notify"

export type DecideInput = {
  autoupdate: boolean | "notify" | undefined
  disabled: boolean
  alwaysNotify: boolean
  isLatest: boolean
  method: Installation.Method
}

export function decideUpgrade(input: DecideInput): UpgradeDecision {
  if (input.disabled || input.autoupdate === false) return "skip"
  if (input.isLatest) return "skip"
  if (input.alwaysNotify || input.autoupdate === "notify") return "notify"
  return "upgrade"
}

export type UpgradeState = {
  pending_version?: string
  checked_at: number
}

const FRESH_MS = 24 * 60 * 60 * 1000

export function isStateFresh(state: UpgradeState): boolean {
  return Date.now() - state.checked_at < FRESH_MS
}

export function isNewerVersion(current: string, candidate: string) {
  if (!semver.valid(current) || !semver.valid(candidate)) return false
  return semver.gt(candidate, current)
}

export function readUpgradeChannelState(kv: Record<string, unknown>, channel: string): UpgradeState | undefined {
  const channels = kv.upgrade_channels
  if (typeof channels !== "object" || channels === null || Array.isArray(channels)) return undefined
  const state = (channels as Record<string, unknown>)[channel]
  if (typeof state === "object" && state !== null) return state as UpgradeState
  return undefined
}

function readUpgradeState(): UpgradeState | undefined {
  try {
    const kvPath = path.join(Global.Path.state, "kv.json")
    const content = fs.readFileSync(kvPath, "utf-8")
    const kv = JSON.parse(content) as Record<string, unknown>
    return readUpgradeChannelState(kv, InstallationChannel)
  } catch {}
}

export function writeUpgradeChannelState(kv: Record<string, unknown>, channel: string, state: UpgradeState) {
  const existing = kv.upgrade_channels
  // Array-shaped channels is corrupt data: keys set on an array are dropped
  // by JSON.stringify, so the write would silently vanish. Replace it.
  const channels = (typeof existing === "object" && existing !== null && !Array.isArray(existing) ? existing : {}) as Record<
    string,
    UpgradeState
  >
  kv.upgrade_channels = channels
  channels[channel] = state
}

export async function writeUpgradeState(state: UpgradeState) {
  const file = path.join(Global.Path.state, "kv.json")
  await Flock.withLock(`tui-kv:${file}`, async () => {
    const kv = await readKvForWrite(file)
    // Read failed for an unknown reason: skip this round rather than rebuild
    // the shared store from scratch — the next background check retries.
    if (kv === undefined) return
    writeUpgradeChannelState(kv, InstallationChannel, state)
    const temp = `${file}.${process.pid}.tmp`
    await Bun.write(temp, JSON.stringify(kv, null, 2))
    await renameWithRetry(temp, file)
  })
}

/**
 * Read the shared kv.json store for a read-modify-write update.
 *
 * - missing file → `{}` (first run; a fresh store is correct)
 * - corrupt store → the old file is copied to `kv.json.corrupt-<ts>` for
 *   inspection, then `{}` is returned. The original stays in place until the
 *   caller atomically replaces it, and the previous content survives on disk
 * - any other read failure → `undefined`; the caller must skip the write,
 *   because rebuilding from an empty store would silently reset every other
 *   feature's keys in kv.json (analytics opt-out, language, crash upload)
 */
export async function readKvForWrite(file: string): Promise<Record<string, unknown> | undefined> {
  try {
    const parsed = await Filesystem.readJson<unknown>(file)
    if (isKvRecord(parsed)) return parsed
  } catch (error) {
    if (Filesystem.isEnoent(error)) return {}
    if (!(error instanceof SyntaxError)) return undefined
  }
  // Corrupt (JSON.parse threw, or the file holds valid JSON with the wrong
  // shape): quarantine a copy and start fresh. Keep the original in place until
  // the caller's atomic rename so concurrent readers never observe ENOENT. If
  // the quarantine copy fails, skip — never overwrite content we could not preserve.
  try {
    await fs.promises.copyFile(file, `${file}.corrupt-${Date.now()}`)
  } catch {
    return undefined
  }
  return {}
}

function isKvRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value)
}

function readKVSkippedVersion(): string | undefined {
  try {
    const kvPath = path.join(Global.Path.state, "kv.json")
    const content = fs.readFileSync(kvPath, "utf-8")
    const kv = JSON.parse(content) as Record<string, unknown>
    const skipped = kv.skipped_version
    if (typeof skipped === "string") return skipped
  } catch {}
}

export async function checkPendingUpgrade() {
  if (Installation.isLocal()) return
  const state = readUpgradeState()
  if (!state || !isStateFresh(state)) return
  if (!state.pending_version) return
  if (!isNewerVersion(InstallationVersion, state.pending_version)) return

  const config = await AppRuntime.runPromise(Config.Service.use((cfg) => cfg.getGlobal()))
  const method = await Installation.method()
  const skipped = readKVSkippedVersion()
  if (skipped && state.pending_version === skipped) return

  const decision = decideUpgrade({
    autoupdate: config.autoupdate,
    disabled: Flag.DEVECO_DISABLE_AUTOUPDATE,
    alwaysNotify: Flag.DEVECO_ALWAYS_NOTIFY_UPDATE,
    isLatest: false,
    method,
  })

  if (decision === "skip") return

  UI.empty()
  UI.println(UI.logo("  "))
  UI.empty()
  prompts.intro(t("upgrade.intro"))
  prompts.log.info(t("upgrade.update_available", { current: InstallationVersion, latest: state.pending_version }))

  if (decision === "notify") {
    const confirm = await prompts.confirm({
      message: t("upgrade.upgrade_now"),
      initialValue: true,
    })
    if (!confirm || prompts.isCancel(confirm)) {
      prompts.outro(t("upgrade.skipping"))
      return
    }
  }

  const isUnknown = method === "unknown"
  await runUpgradeWithInterrupt(isUnknown ? "npm" : method, isUnknown ? InstallationChannel : state.pending_version)
}

export async function checkUpgradeBackground() {
  if (Installation.isLocal()) return
  if (Flag.DEVECO_DISABLE_AUTOUPDATE) return
  const config = await AppRuntime.runPromise(Config.Service.use((cfg) => cfg.getGlobal()))
  const method = await Installation.method()
  const latest = await Installation.latest(method).catch(() => undefined)

  if (!latest) return

  const now = Date.now()

  if (!isNewerVersion(InstallationVersion, latest)) {
    await writeUpgradeState({ checked_at: now })
    return
  }

  const prevState = readUpgradeState()
  const isNewVersion = !prevState?.pending_version || prevState.pending_version !== latest

  await writeUpgradeState({ pending_version: latest, checked_at: now })

  const decision = decideUpgrade({
    autoupdate: config.autoupdate,
    disabled: Flag.DEVECO_DISABLE_AUTOUPDATE,
    alwaysNotify: Flag.DEVECO_ALWAYS_NOTIFY_UPDATE,
    isLatest: false,
    method,
  })

  if (decision === "notify" && isNewVersion) {
    GlobalBus.emit("event", {
      directory: "global",
      payload: {
        type: Installation.Event.UpdateAvailable.type,
        properties: { version: latest },
      },
    })
  }
}

async function runUpgradeWithInterrupt(method: Installation.Method, target: string) {
  while (true) {
    let interrupted = false
    const handler = () => { interrupted = true }
    process.on("SIGINT", handler)

    const spinner = prompts.spinner()
    spinner.start(t("upgrade.installing_via", { method }))

    const err = await Installation.upgrade(method, target).catch((e: unknown) => e)

    process.off("SIGINT", handler)

    if (err) {
      spinner.stop(t("upgrade.upgrade_failed"), 1)
      if (interrupted) {
        const cont = await prompts.confirm({
          message: t("upgrade.interrupted"),
          initialValue: true,
        })
        if (prompts.isCancel(cont) || !cont) {
          prompts.outro(t("upgrade.cancelled"))
          process.exit(0)
        }
        continue
      }
      prompts.log.error(
        err instanceof Installation.UpgradeFailedError ? err.stderr : errorMessage(err),
      )
      prompts.outro(t("upgrade.done"))
      return
    }

    spinner.stop(t("upgrade.upgraded_to", { target }))
    await writeUpgradeState({ checked_at: Date.now() })
    prompts.outro("\x1b[1m" + t("upgrade.restart") + "\x1b[0m")
    process.exit(0)
  }
}
