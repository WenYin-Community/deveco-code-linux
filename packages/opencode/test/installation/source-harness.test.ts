import { $ } from "bun"
import { expect, test } from "bun:test"
import path from "node:path"
import { pathToFileURL } from "node:url"
import {
  checkHarness,
  checkoutHarness,
  configureHost,
  harnessPackage,
  installHarness,
  releaseVersion,
} from "../../script/prepare-harness"
import { BuiltinHarness } from "../../src/plugin/builtin-harness"
import { harnessName } from "../../src/plugin/harness-package"
import { tmpdir } from "../fixture/fixture"

test("source release uses a branch and never substitutes the default branch or a tag", async () => {
  await using remote = await tmpdir({ git: true })
  await using local = await tmpdir()
  const sha = (await $`git rev-parse HEAD`.cwd(remote.path).text()).trim()
  await $`git branch 0.4.0`.cwd(remote.path)
  await $`git tag tag-only`.cwd(remote.path)
  await $`git commit --allow-empty -m newer`.cwd(remote.path).quiet()
  const fetch = (name: string) => checkoutHarness(path.join(local.path, "checkout"), name, remote.path)
  expect(await fetch("0.4.0")).toBe(sha)
  await expect(fetch("tag-only")).rejects.toThrow("Cannot fetch matching Harness branch")
  await expect(fetch("missing")).rejects.toThrow("Cannot fetch matching Harness branch")
  await expect(fetch("0.4.0:other")).rejects.toThrow("Invalid Harness branch")
  await expect(fetch("")).rejects.toThrow("Invalid Harness branch")
}, 30_000)

test("Harness commit pins resolve only within the matching branch's history", async () => {
  await using remote = await tmpdir({ git: true })
  await using local = await tmpdir()
  const head = async () => (await $`git rev-parse HEAD`.cwd(remote.path).text()).trim()
  const base = await head()
  await $`git commit --allow-empty -m unrelated`.cwd(remote.path).quiet()
  const other = await head()
  await $`git checkout -b 0.4.0 ${base}`.cwd(remote.path).quiet()
  await $`git commit --allow-empty -m latest`.cwd(remote.path).quiet()
  const fetch = (commit: string) =>
    checkoutHarness(path.join(local.path, commit || "tip"), "0.4.0", remote.path, commit)
  expect(await fetch("")).toBe(await head())
  expect(await fetch(base)).toBe(base)
  expect(await fetch(base.slice(0, 7).toUpperCase())).toBe(base)
  await expect(fetch(other)).rejects.toThrow("is not on branch 0.4.0")
  await expect(fetch("HEAD~1")).rejects.toThrow("Invalid Harness commit")
  await expect(fetch(base.slice(0, 6))).rejects.toThrow("Invalid Harness commit")
}, 30_000)

test("source release accepts exact versions only", () => {
  expect(releaseVersion("v0.4.0-test.rc2")).toBe("0.4.0-test.rc2")
  expect(releaseVersion("0.4.0")).toBe("0.4.0")
  for (const spec of ["", "^0.4.0", "latest", "0.4.0-01", "0.4.0-.", "0.4.0\nOTHER=value"]) {
    expect(() => releaseVersion(spec)).toThrow("Invalid release version")
  }
})

test("only Studio accepts a four-part numeric release version", () => {
  expect(releaseVersion("26.1.0.434", "studio")).toBe("26.1.0.434")
  expect(releaseVersion("v26.1.0.434", "studio")).toBe("26.1.0.434")
  expect(releaseVersion("0.0.0-test.0", "studio")).toBe("0.0.0-test.0")
  expect(releaseVersion("1.0.0", "studio")).toBe("1.0.0")
  expect(() => releaseVersion("26.1.0.434")).toThrow("Invalid release version")
  for (const spec of ["26.1.0.", "26.1.0.0434", "26.1.0.434.1", "26.1.0.434-beta", "26.1.0.434\nOTHER=value"]) {
    expect(() => releaseVersion(spec, "studio")).toThrow("Invalid release version")
  }
})

test.each(["deveco", "deveco-test"])("prepares only the matching @%s Harness for the host", async (scope) => {
  await using tmp = await tmpdir()
  const file = path.join(tmp.path, "package.json")
  const other = { example: "2.0.0" }
  const before = { ...other, "@deveco-test/deveco-harness": "0.1.0", "@deveco/deveco-harness": "0.2.0" }
  await Bun.write(file, JSON.stringify({ builtinPlugins: before, dependencies: before }))
  const name = harnessName(scope)
  await configureHost(file, name, "1.0.0")
  expect(await Bun.file(file).json()).toEqual({
    builtinPlugins: { ...other, [`@${scope}/deveco-harness`]: "1.0.0" },
    dependencies: other,
  })
})

test("rejects unknown scopes before constructing package paths", () => {
  expect(() => harnessName("other")).toThrow("Invalid Harness scope")
  expect(() => harnessName("deveco/../other")).toThrow("Invalid Harness scope")
})

test.each(["deveco", "deveco-test"])("@%s Harness staging keeps JS and omits optional native addons", async (scope) => {
  await using tmp = await tmpdir()
  const pack = async (name: string, fields: Record<string, unknown> = {}) => {
    const root = path.join(tmp.path, name)
    await Bun.write(path.join(root, "package.json"), JSON.stringify({ name, version: "1.0.0", ...fields }))
    await $`bun pm pack --ignore-scripts --filename package.tgz`.cwd(root).quiet()
    return path.join(root, "package.tgz").replaceAll("\\", "/")
  }
  await Bun.write(path.join(tmp.path, "addon/binding.node"), "fixture")
  const addon = await pack("addon")
  const codec = await pack("codec", { optionalDependencies: { addon: `file:${addon}` } })
  const name = harnessName(scope)
  const archive = await pack(name, { dependencies: { codec: `file:${codec}` } })
  const dir = path.join(tmp.path, "staging")
  await installHarness(dir, archive, name)
  expect((await Bun.file(path.join(dir, "node_modules", name, "package.json")).json()).name).toBe(name)
  expect(await Bun.file(path.join(dir, "node_modules/codec/package.json")).exists()).toBe(true)
  expect(await Bun.file(path.join(dir, "node_modules/addon/package.json")).exists()).toBe(false)
})

test("a platform binary resolves its main package's bundled Harness before a hoisted copy", async () => {
  await using tmp = await tmpdir()
  const modules = path.join(tmp.path, "node_modules")
  const host = path.join(modules, "@deveco", "deveco-code")
  const platform = path.join(modules, "@deveco", "deveco-code-darwin-arm64")
  const nested = path.join(host, "node_modules", harnessPackage)
  await Bun.write(path.join(host, "package.json"), JSON.stringify({ bundleDependencies: [harnessPackage] }))
  for (const root of [nested, path.join(modules, harnessPackage)]) {
    await Bun.write(
      path.join(root, "package.json"),
      JSON.stringify({
        name: harnessPackage,
        version: "0.4.0",
        exports: { "./server": "./dist/index.js" },
      }),
    )
    await Bun.write(path.join(root, "dist/index.js"), "export default {}")
  }
  await checkHarness(host, "0.4.0")
  await expect(checkHarness(host, "0.4.1")).rejects.toThrow("Expected")
  const flags = { root: platform, disableDefaultPlugins: false, pure: false }
  expect(BuiltinHarness.origin(flags)?.spec).toBe(pathToFileURL(path.join(nested, "dist/index.js")).href)
  expect(BuiltinHarness.origin({ ...flags, pure: true })).toBeUndefined()
  expect(BuiltinHarness.origin({ ...flags, disableDefaultPlugins: true })).toBeUndefined()
})
