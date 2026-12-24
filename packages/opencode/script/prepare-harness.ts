#!/usr/bin/env bun
// Runs before the host workspace is installed. Use only Bun and Node built-ins.
import { $ } from "bun"
import { rename } from "node:fs/promises"
import path from "node:path"
import { createRequire } from "node:module"

import { harnessName, legacyHarness, officialHarness } from "../src/plugin/harness-package"

const scope = process.env.DEVECO_SCOPE || "deveco"
export const harnessPackage = harnessName(scope)
const repository = "https://gitcode.com/openharmony-sig/deveco_harness.git"

export function releaseVersion(input: string, target: "npm" | "studio" = "npm") {
  const version = input.replace(/^v/, "")
  const parts =
    /^(\d+\.\d+\.\d+)(?:-([a-zA-Z0-9-]+(?:\.[a-zA-Z0-9-]+)*))?$/.exec(version) ??
    (target === "studio" ? /^(\d+\.\d+\.\d+\.\d+)$/.exec(version) : null)
  if (!parts || parts.slice(1).some((part) => part?.split(".").some((item) => /^0\d+$/.test(item)))) {
    throw new Error(`Invalid release version: ${input}`)
  }
  return version
}

export async function checkoutHarness(dir: string, branch: string, remote = repository, commit = "") {
  const ref = `refs/heads/${branch}`
  if (!branch || (await $`git check-ref-format ${ref}`.quiet().nothrow()).exitCode !== 0) {
    throw new Error(`Invalid Harness branch: ${branch}`)
  }
  if (commit && !/^[0-9a-f]{7,40}$/i.test(commit)) throw new Error(`Invalid Harness commit: ${commit}`)
  await $`git init --quiet ${dir}`
  // An exact heads ref excludes tags and avoids a second lookup of a moving branch.
  const depth = commit ? [] : ["--depth=1"]
  const fetch = await $`git fetch ${depth} --no-tags ${remote} ${ref}`.cwd(dir).nothrow()
  if (fetch.exitCode !== 0) throw new Error(`Cannot fetch matching Harness branch ${ref} from ${remote}`)
  let target = "FETCH_HEAD"
  if (commit) {
    // Resolve short SHAs only among commits reachable from the fetched branch.
    const history = await $`git rev-list FETCH_HEAD`.cwd(dir).text()
    const matches = history.split(/\r?\n/).filter((sha) => sha.startsWith(commit.toLowerCase()))
    if (!matches.length) throw new Error(`Harness commit ${commit} is not on branch ${branch}`)
    if (matches.length > 1) throw new Error(`Ambiguous Harness commit ${commit} on ${branch}, use the full SHA`)
    target = matches[0]
  }
  await $`git checkout --detach ${target}`.cwd(dir)
  return (await $`git rev-parse HEAD`.cwd(dir).text()).trim()
}

export async function configureHost(file: string, name: string, version: string) {
  const pkg = await Bun.file(file).json()
  for (const key of [legacyHarness, officialHarness]) {
    delete pkg.builtinPlugins[key]
    delete pkg.dependencies[key]
  }
  pkg.builtinPlugins[name] = version
  await Bun.write(file, JSON.stringify(pkg, null, 2) + "\n")
}

export async function installHarness(dir: string, archive: string, name = harnessPackage) {
  const dependencies = { [name]: `file:${archive.replaceAll("\\", "/")}` }
  await Bun.write(path.join(dir, "package.json"), JSON.stringify({ private: true, dependencies }))
  // Only this staging tree is shared across platforms. Keep native optional
  // dependencies selected for the build runner out of the portable host.
  await $`bun install --production --omit=optional --ignore-scripts --no-save --linker=hoisted --backend=copyfile`.cwd(
    dir,
  )
}

export async function checkHarness(dir: string, version: string, name = harnessPackage) {
  const root = path.join(dir, "node_modules", name)
  const manifest = await Bun.file(path.join(root, "package.json")).json()
  if (manifest.name !== name || manifest.version !== version) {
    throw new Error(`Expected ${name}@${version}, found ${manifest.name}@${manifest.version}`)
  }
  const entry = createRequire(path.join(dir, "package.json")).resolve(`${name}/server`)
  if (!entry.startsWith(root + path.sep) || !(await Bun.file(entry).exists())) {
    throw new Error(`Harness entry is not bundled: ${entry}`)
  }
}

if (import.meta.main) {
  const branch = process.env.ATOMGIT_REF_NAME ?? ""
  const ref = process.env.ATOMGIT_REF
  if (ref && ref !== `refs/heads/${branch}`) throw new Error(`Select a branch, got ${ref}`)
  const archiveOnly = process.argv.includes("--archive-only")
  const version = releaseVersion(process.env.DEVECO_VERSION ?? "", archiveOnly ? "studio" : "npm")
  const dir = process.env.DEVECO_HARNESS_DIR
  if (!dir || !path.isAbsolute(dir)) throw new Error("Expected an isolated DEVECO_HARNESS_DIR")
  const source = path.join(dir, "source")
  const commit = await checkoutHarness(source, branch, repository, process.env.HARNESS_COMMIT)
  const host = (await $`git rev-parse HEAD`.text()).trim()
  console.log(`Building ${harnessPackage}@${version} from ${branch} (${commit}) for DevEco Code ${version} (${host})`)
  await $`bun install --frozen-lockfile --backend=copyfile`.cwd(source)
  await $`bun run release --pack --scope ${scope} --version ${version}`.cwd(source)
  const archive = path.join(source, `${scope}-deveco-harness-${version}.tgz`)
  if (!(await Bun.file(archive).exists())) throw new Error(`Missing Harness archive: ${archive}`)
  if (archiveOnly) {
    // Studio installs the archive separately for each target OS and CPU.
    await rename(archive, path.join(dir, "harness.tgz"))
  } else {
    await installHarness(dir, archive)
    await checkHarness(dir, version)
  }
  if (process.argv.includes("--configure-host")) {
    await configureHost(path.join(import.meta.dir, "../package.json"), harnessPackage, version)
  }
  const provenance = { branch, host, commit, version, scope }
  await Bun.write(path.join(dir, "harness-source.json"), JSON.stringify(provenance, null, 2))
}
