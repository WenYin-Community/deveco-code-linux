#!/usr/bin/env bun
import { $ } from "bun"
import pkg from "../package.json"
import { Script } from "@opencode-ai/script"
import { copyLicenses, licenseFiles } from "@opencode-ai/script/license"
import { fileURLToPath } from "url"
import path from "path"
import fs from "node:fs/promises"
import { checkHarness, harnessPackage } from "./prepare-harness"
import { stageNpmSkills } from "./skill-sources"

const dir = fileURLToPath(new URL("..", import.meta.url))
process.chdir(dir)

const scope = process.env.DEVECO_SCOPE || "deveco"
const registry = process.env.NPM_REGISTRY || "https://registry.npmjs.org"
const token = process.env.NPM_TOKEN
const packOnly = process.argv.includes("--pack")
const harnessDir = process.env.DEVECO_HARNESS_DIR
const plugins: Record<string, string> = pkg.builtinPlugins
const harnessVersion = plugins[harnessPackage]
// HarmonyOS arm64 is prebuilt and published from a separate repo, so it never lands in
// ./dist and is never compiled here. It gates itself via its own os/cpu fields. That repo
// must publish this exact version; npm silently skips an optional dependency whose version
// does not exist, which would leave HarmonyOS installs without a binary.
const hmosPackageName = `@${scope}/deveco-code-openharmony-arm64`

async function published(name: string, version: string) {
  return (await $`npm view ${name}@${version} version --registry ${registry}`.nothrow()).exitCode === 0
}

// Bun's shell aborts when a glob matches nothing (`rm -f *.tgz` fails in a clean dir),
// so tarball cleanup goes through Bun APIs instead. delete() throws ENOENT on a missing
// file, so each tarball is existence-checked first.
async function removeTarballs(cwd: string) {
  await Promise.all(
    Array.from(new Bun.Glob("*.tgz").scanSync(cwd), async (file) => {
      const tarball = Bun.file(path.join(cwd, file))
      if (await tarball.exists()) await tarball.delete()
    }),
  )
}

async function publish(cwd: string, name: string, version: string) {
  if (process.platform !== "win32") await $`chmod -R 755 .`.cwd(cwd)
  if (packOnly) {
    await removeTarballs(cwd)
    await $`bun pm pack --ignore-scripts --quiet --filename package.tgz`.cwd(cwd)
    return
  }
  if (await published(name, version)) {
    console.log(`already published ${name}@${version}`)
    await removeTarballs(cwd)
    return
  }
  await $`bun pm pack`.cwd(cwd)
  if (token) {
    await $`npm publish *.tgz --access public --registry ${registry} --tag ${Script.channel} --//registry.npmjs.org/:_authToken=${token}`.cwd(
      cwd,
    )
  } else {
    await $`npm publish *.tgz --access public --tag ${Script.channel}`.cwd(cwd)
  }
  await removeTarballs(cwd)
}

const ALLOWED_PLATFORMS = new Set(["darwin-arm64", "darwin-x64", "win32-x64"])

const binaries: Record<string, { version: string; dir: string }> = {}
for (const filepath of new Bun.Glob("*/package.json").scanSync({ cwd: "./dist" })) {
  const distPkg = (await Bun.file(`./dist/${filepath}`).json()) as {
    name: string
    version: string
    os?: string[]
    cpu?: string[]
    dependencies?: Record<string, string>
  }
  const platform = `${distPkg.os?.[0]}-${distPkg.cpu?.[0]}`
  if (!ALLOWED_PLATFORMS.has(platform)) {
    console.log(`Skipping ${distPkg.name} (${platform})`)
    continue
  }
  if (harnessDir && (distPkg.dependencies?.[harnessPackage] || distPkg.version !== Script.version)) {
    throw new Error(`Rebuild ${distPkg.name} with the prepared Harness before packaging`)
  }
  binaries[distPkg.name] = { version: distPkg.version, dir: path.dirname(filepath) }
}
console.log("binaries:", Object.fromEntries(Object.entries(binaries).map(([k, v]) => [k, v.version])))
const version = Object.values(binaries)[0]?.version
if (!version) throw new Error("No supported platform packages in dist")

const host = path.join(dir, "dist", pkg.name)
await fs.mkdir(host, { recursive: true })
await fs.cp("./bin", path.join(host, "bin"), { recursive: true })
await fs.copyFile("./script/postinstall.mjs", path.join(host, "postinstall.mjs"))
await copyLicenses(host)
const skillFiles = await stageNpmSkills(host)
await fs.copyFile("../../README.md", path.join(host, "README.md"))
await fs.copyFile("../../CHANGELOG.md", path.join(host, "CHANGELOG.md"))

if (harnessDir) {
  if (!packOnly) throw new Error("Use --pack and verify the bundled Harness before publishing")
  const source = await Bun.file(path.join(harnessDir, "harness-source.json")).json()
  if (
    source.scope !== scope ||
    harnessVersion !== version ||
    source.version !== harnessVersion ||
    source.branch !== process.env.ATOMGIT_REF_NAME ||
    source.host !== (await $`git rev-parse HEAD`.text()).trim()
  ) {
    throw new Error("Prepared Harness does not match this build")
  }
  await fs.cp(path.join(harnessDir, "node_modules"), path.join(host, "node_modules"), {
    recursive: true,
    force: false,
    errorOnExist: true,
  })
  await Bun.write(path.join(host, "harness-source.json"), JSON.stringify(source, null, 2))
}

await Bun.file(`./dist/${pkg.name}/package.json`).write(
  JSON.stringify(
    {
      name: `@${scope}/deveco-code`,
      bin: {
        [pkg.name]: `./bin/${pkg.name}`,
      },
      scripts: {
        postinstall: "bun ./postinstall.mjs || node ./postinstall.mjs",
      },
      version: version,
      license: pkg.license,
      os: ["darwin", "linux", "win32", "openharmony"],
      cpu: ["arm64", "x64"],
      files: [
        "bin/**/*",
        "dist/skill/**/*",
        "postinstall.mjs",
        "README.md",
        "CHANGELOG.md",
        ...licenseFiles,
        ...(harnessDir ? ["harness-source.json"] : []),
      ],
      ...(harnessDir ? { bundleDependencies: [harnessPackage] } : {}),
      optionalDependencies: {
        ...Object.fromEntries(Object.entries(binaries).map(([k, v]) => [k, v.version])),
        [hmosPackageName]: version,
      },
      dependencies: {
        ...pkg.builtinPlugins,
      },
    },
    null,
    2,
  ),
)

if (harnessDir) await checkHarness(host, harnessVersion)
const tasks = Object.entries(binaries).map(async ([name, { version, dir }]) => {
  await publish(`./dist/${dir}`, name, version)
})
await Promise.all(tasks)
await publish(`./dist/${pkg.name}`, `@${scope}/deveco-code`, version)
const entries = packOnly ? new Set((await $`tar -tf package.tgz`.cwd(host).text()).split(/\r?\n/)) : undefined
if (entries) {
  for (const file of skillFiles) {
    if (!entries.has(`package/${file}`)) throw new Error(`Missing built-in Skill file: ${file}`)
  }
  for (const entry of entries) {
    if (entry.endsWith(".node")) throw new Error(`Unexpected native addon in the cross-platform main package: ${entry}`)
  }
}
if (harnessDir && entries) {
  for (const file of [
    "package.json",
    "dist/index.js",
    "dist/skill/deveco-cli/SKILL.md",
    "vendor/deveco-cli/node_modules/@deveco/deveco-cli/cli.js",
    "vendor/homegraph/mcp-tool-schemas.json",
    "vendor/ui-verification-mcp/uiVerification.mjs",
  ]) {
    if (!entries.has(`package/node_modules/${harnessPackage}/${file}`))
      throw new Error(`Missing bundled Harness file: ${file}`)
  }
}
