import { createRequire } from "node:module"
import path from "node:path"
import { checkHarness } from "../../../packages/opencode/script/prepare-harness"
import { harnessName } from "../../../packages/opencode/src/plugin/harness-package"

export async function bundleBuiltinPlugins(destination: string, target: string, archive?: string) {
  const platforms = {
    "darwin-arm64": { os: "darwin", cpu: "arm64" },
    "darwin-x64": { os: "darwin", cpu: "x64" },
    "win32-x64": { os: "win32", cpu: "x64" },
    "win32-x64-baseline": { os: "win32", cpu: "x64" },
  } as const
  if (!(target in platforms)) throw new Error(`Unsupported CLI target: ${target}`)
  const platform = platforms[target as keyof typeof platforms]
  const manifest = path.resolve(destination, "package.json")
  const original = await Bun.file(manifest).text()
  const pkg = JSON.parse(original) as { name: string; dependencies?: Record<string, string> }
  const plugins = Object.keys(pkg.dependencies ?? {})
  if (!archive) {
    if (!plugins.length) return
    await install(destination, platform)
  } else {
    const scope = /^@([^/]+)\//.exec(pkg.name)?.[1]
    if (!scope) throw new Error(`Missing host scope in ${manifest}`)
    const harnessPackage = harnessName(scope)
    const version = pkg.dependencies?.[harnessPackage]
    if (!version) throw new Error(`Missing ${harnessPackage} version in ${manifest}`)
    if (!path.isAbsolute(archive) || !(await Bun.file(archive).exists())) {
      throw new Error(`Missing local Harness archive: ${archive}`)
    }
    // Only the installer needs the CI path. The JAR must retain the release version.
    const dependencies = { ...pkg.dependencies, [harnessPackage]: `file:${archive.replaceAll("\\", "/")}` }
    try {
      await Bun.write(manifest, JSON.stringify({ ...pkg, dependencies }))
      await install(destination, platform)
    } finally {
      await Bun.write(manifest, original)
    }
    await checkHarness(destination, version, harnessPackage)
  }

  const require = createRequire(manifest)
  for (const plugin of plugins) {
    require.resolve(`${plugin}/server`)
  }
  console.log(`Bundled Studio plugins for ${target}: ${plugins.join(", ")}`)
}

async function install(destination: string, platform: { os: string; cpu: string }) {
  // Studio extracts these files without running a package manager. Install at
  // build time for the target platform, including when cross-compiling.
  const proc = Bun.spawn(
    [
      process.execPath,
      "install",
      "--production",
      "--ignore-scripts",
      "--no-save",
      "--linker=hoisted",
      "--backend=copyfile",
      `--os=${platform.os}`,
      `--cpu=${platform.cpu}`,
    ],
    { cwd: destination, stdout: "inherit", stderr: "inherit" },
  )
  if ((await proc.exited) !== 0) throw new Error("Failed to install bundled Studio plugins")
}

if (import.meta.main) {
  const [destination, target] = process.argv.slice(2)
  if (!destination || !target) throw new Error("Expected destination and CLI target")
  const dir = process.env.DEVECO_STUDIO_HARNESS_DIR
  await bundleBuiltinPlugins(destination, target, dir && path.join(dir, "harness.tgz"))
}
