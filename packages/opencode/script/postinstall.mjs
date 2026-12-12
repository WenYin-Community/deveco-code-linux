#!/usr/bin/env node

import childProcess from "child_process"
import fs from "fs"
import os from "os"
import path from "path"
import { createRequire } from "module"
import { fileURLToPath } from "url"

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const require = createRequire(import.meta.url)
const packageJson = JSON.parse(fs.readFileSync(path.join(__dirname, "package.json"), "utf8"))

const platformMap = {
  darwin: "darwin",
  linux: "linux",
  win32: "windows",
}
const archMap = {
  x64: "x64",
  arm64: "arm64",
  arm: "arm",
}

const platform = platformMap[os.platform()] ?? os.platform()
const arch = archMap[os.arch()] ?? os.arch()
const scope = packageJson.name && packageJson.name.includes("/") ? packageJson.name.split("/")[0] : "@deveco"
const base = `${scope}/deveco-code-${platform}-${arch}`
const sourceBinary = platform === "windows" ? "deveco.exe" : "deveco"
// OpenHarmony: the npm bin shim is the launcher script bin/deveco, which
// resolves the real binary from the platform package under node_modules at
// runtime, so a landed copy at bin/deveco.exe has no consumer — dead weight
// (hard links fail on OHOS filesystems, degrading to a ~200MB duplicate) and
// a confusing .exe name on HarmonyOS devices. The fallback landing spot uses
// the launcher's cache name bin/.deveco, which it prefers over scanning
// node_modules. Other platforms land the platform-named binary beside the
// launcher.
const isOhos = platform === "openharmony"
const targetBinary = path.join(__dirname, "bin", isOhos ? ".deveco" : sourceBinary)
function supportsAvx2() {
  if (arch !== "x64") return false

  if (platform === "linux") {
    try {
      return /(^|\s)avx2(\s|$)/i.test(fs.readFileSync("/proc/cpuinfo", "utf8"))
    } catch {
      return false
    }
  }

  if (platform === "darwin") {
    try {
      const result = childProcess.spawnSync("sysctl", ["-n", "hw.optional.avx2_0"], {
        encoding: "utf8",
        timeout: 1500,
      })
      if (result.status !== 0) return false
      return (result.stdout || "").trim() === "1"
    } catch {
      return false
    }
  }

  if (platform === "windows") {
    const command =
      '(Add-Type -MemberDefinition "[DllImport(""kernel32.dll"")] public static extern bool IsProcessorFeaturePresent(int ProcessorFeature);" -Name Kernel32 -Namespace Win32 -PassThru)::IsProcessorFeaturePresent(40)'

    for (const executable of ["powershell.exe", "pwsh.exe", "pwsh", "powershell"]) {
      try {
        const result = childProcess.spawnSync(executable, ["-NoProfile", "-NonInteractive", "-Command", command], {
          encoding: "utf8",
          timeout: 3000,
          windowsHide: true,
        })
        if (result.status !== 0) continue
        const output = (result.stdout || "").trim().toLowerCase()
        if (output === "true" || output === "1") return true
        if (output === "false" || output === "0") return false
      } catch {
        continue
      }
    }
  }

  return false
}

function isMusl() {
  if (platform !== "linux") return false

  try {
    if (fs.existsSync("/etc/alpine-release")) return true
  } catch {
    // Ignore filesystem probes that are blocked by the host.
  }

  try {
    const result = childProcess.spawnSync("ldd", ["--version"], { encoding: "utf8" })
    return `${result.stdout || ""}${result.stderr || ""}`.toLowerCase().includes("musl")
  } catch {
    return false
  }
}

function packageNames() {
  const baseline = arch === "x64" && !supportsAvx2()

  if (platform === "linux") {
    if (isMusl()) {
      if (arch === "x64")
        return baseline
          ? [`${base}-baseline-musl`, `${base}-musl`, `${base}-baseline`, base]
          : [`${base}-musl`, `${base}-baseline-musl`, base, `${base}-baseline`]
      return [`${base}-musl`, base]
    }

    if (arch === "x64")
      return baseline
        ? [`${base}-baseline`, base, `${base}-baseline-musl`, `${base}-musl`]
        : [base, `${base}-baseline`, `${base}-musl`, `${base}-baseline-musl`]
    return [base, `${base}-musl`]
  }

  if (arch === "x64") return baseline ? [`${base}-baseline`, base] : [base, `${base}-baseline`]
  return [base]
}

function resolvePackageDir(name) {
  const packageJsonPath = require.resolve(`${name}/package.json`)
  return path.dirname(packageJsonPath)
}

function resolveBinary(name) {
  const binaryPath = path.join(resolvePackageDir(name), "bin", sourceBinary)
  if (!fs.existsSync(binaryPath)) throw new Error(`Binary not found at ${binaryPath}`)
  return binaryPath
}

function copyDir(src, dst) {
  if (!fs.existsSync(dst)) fs.mkdirSync(dst, { recursive: true })
  for (const entry of fs.readdirSync(src, { withFileTypes: true })) {
    const srcPath = path.join(src, entry.name)
    const dstPath = path.join(dst, entry.name)
    if (entry.isDirectory()) {
      copyDir(srcPath, dstPath)
    } else {
      fs.copyFileSync(srcPath, dstPath)
      if (process.platform !== "win32") {
        fs.chmodSync(dstPath, fs.statSync(srcPath).mode)
      }
    }
  }
}

function copyVendor(packageDir) {
  const vendorSrc = path.join(packageDir, "vendor")
  const vendorDst = path.join(__dirname, "vendor")
  if (fs.existsSync(vendorSrc)) {
    copyDir(vendorSrc, vendorDst)
    // Windows packs often drop Unix +x; force it back on macOS/Linux install.
    ensureVendorExecutables(vendorDst)
    ensureVendorExecutables(path.join(packageDir, "vendor"))
  }
}

/** Restore execute bits lost when packages are built/published from Windows. */
function ensureVendorExecutables(vendorRoot) {
  if (process.platform === "win32" || !fs.existsSync(vendorRoot)) return

  const stack = [vendorRoot]
  while (stack.length > 0) {
    const dir = stack.pop()
    let entries
    try {
      entries = fs.readdirSync(dir, { withFileTypes: true })
    } catch {
      continue
    }
    for (const entry of entries) {
      const full = path.join(dir, entry.name)
      if (entry.isDirectory()) {
        stack.push(full)
        continue
      }
      if (!entry.isFile()) continue
      // Top-level vendor/ripgrep/rg and nested @vscode/ripgrep*/**/rg
      if (entry.name === "rg") {
        try {
          fs.chmodSync(full, 0o755)
        } catch {
          // Best-effort; ignore files we cannot chmod.
        }
      }
    }
  }
}

function installPackage(name) {
  const version = packageJson.optionalDependencies?.[name]
  if (!version) return

  const temp = fs.mkdtempSync(path.join(os.tmpdir(), "opencode-install-"))
  try {
    const result = childProcess.spawnSync(
      "npm",
      ["install", "--ignore-scripts", "--no-save", "--loglevel=error", "--prefix", temp, `${name}@${version}`],
      { stdio: "inherit", windowsHide: true },
    )
    if (result.status !== 0) return
    const packageDir = path.join(temp, "node_modules", name)
    copyBinary(path.join(packageDir, "bin", sourceBinary), targetBinary)
    copyVendor(packageDir)
    return true
  } finally {
    fs.rmSync(temp, { recursive: true, force: true })
  }
}

function copyBinary(source, target) {
  if (!fs.existsSync(source)) throw new Error(`Binary not found at ${source}`)
  fs.mkdirSync(path.dirname(target), { recursive: true })
  if (fs.existsSync(target)) fs.unlinkSync(target)
  try {
    fs.linkSync(source, target)
  } catch {
    fs.copyFileSync(source, target)
  }
  fs.chmodSync(target, 0o755)
}

function verifyBinary(binary = targetBinary) {
  const result = childProcess.spawnSync(binary, ["--version"], {
    encoding: "utf8",
    stdio: "ignore",
    windowsHide: true,
  })
  return result.status === 0
}

// Self-heal OpenHarmony upgrades: earlier packages landed a redundant
// bin/deveco.exe copy. Only clean up when the launcher script is present, so
// package shapes whose bin shim points directly at a binary are never touched.
function removeStaleOhosLanding() {
  if (!isOhos) return
  if (!fs.existsSync(path.join(__dirname, "bin", "deveco"))) return
  for (const stale of [path.join(__dirname, "bin", "deveco.exe"), targetBinary]) {
    try {
      if (fs.existsSync(stale)) fs.unlinkSync(stale)
    } catch {
      // best-effort cleanup
    }
  }
}

function main() {
  removeStaleOhosLanding()
  for (const name of packageNames()) {
    try {
      const packageDir = resolvePackageDir(name)
      const binaryPath = resolveBinary(name)
      if (!isOhos) copyBinary(binaryPath, targetBinary)
      copyVendor(packageDir)
      if (verifyBinary(isOhos ? binaryPath : targetBinary)) return
    } catch {
      if (installPackage(name) && verifyBinary()) return
    }
  }

  throw new Error(
    `It seems your package manager failed to install the right deveco-code package. Try manually installing ${packageNames()
      .map((name) => JSON.stringify(name))
      .join(" or ")}.`,
  )
}

try {
  main()
} catch (error) {
  console.error(error.message)
  process.exit(1)
}
