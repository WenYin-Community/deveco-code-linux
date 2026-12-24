import { $ } from "bun"
import { describe, expect, test } from "bun:test"
import path from "node:path"
import { pathToFileURL } from "node:url"
import { bundleBuiltinPlugins } from "../../../../integrations/intellij-plugin/script/bundle-builtin-plugins"
import { BuiltinHarness } from "../../src/plugin/builtin-harness"
import { PluginLoader } from "../../src/plugin/loader"
import { tmpdir } from "../fixture/fixture"

describe("Studio bundled Harness", () => {
  test.each([
    ["win32-x64", "manifest", "deveco-test"],
    ["darwin-arm64", "manifest", "deveco-test"],
    ["win32-x64", "source", "deveco"],
    ["darwin-x64", "source", "deveco"],
    ["darwin-arm64", "source", "deveco"],
    ["win32-x64", "source", "deveco-test"],
    ["darwin-x64", "source", "deveco-test"],
    ["darwin-arm64", "source", "deveco-test"],
  ])("installs a loadable offline plugin for %s from %s under @%s", async (target, mode, scope) => {
    await using tmp = await tmpdir()
    const name = `@${scope}/deveco-harness`
    const version = mode === "source" ? "26.1.0.434" : "0.0.0"
    const source = path.join(tmp.path, "package")
    const destination = path.join(tmp.path, "IDE system with spaces", "@deveco")
    const marker = path.join(tmp.path, "postinstall-ran")
    await Bun.write(
      path.join(source, "package.json"),
      JSON.stringify({
        name,
        version,
        type: "module",
        exports: { "./server": "./dist/index.js" },
        scripts: { postinstall: "node postinstall.cjs" },
      }),
    )
    await Bun.write(
      path.join(source, "dist/index.js"),
      'export default { id: "deveco-harness", server: async () => ({}) }',
    )
    await Bun.write(
      path.join(source, "postinstall.cjs"),
      `require("node:fs").writeFileSync(${JSON.stringify(marker)}, "ran")`,
    )
    await Bun.write(path.join(source, "dist/skill/example/SKILL.md"), "---\nname: example\n---\nExample skill")
    const archive = path.join(tmp.path, "harness.tgz")
    await $`tar -czf ${archive} -C ${tmp.path} package`
    const manifest = {
      name: `@${scope}/deveco-code-${target}`,
      version,
      private: true,
      os: [target.startsWith("win32") ? "win32" : "darwin"],
      cpu: [target.endsWith("arm64") ? "arm64" : "x64"],
      dependencies: { [name]: mode === "source" ? version : `file:${archive.replaceAll("\\", "/")}` },
    }
    await Bun.write(path.join(destination, "package.json"), JSON.stringify(manifest))

    await bundleBuiltinPlugins(destination, target, mode === "source" ? archive : undefined)

    const harness = path.join(destination, "node_modules", name)
    const origin = BuiltinHarness.origin({
      root: destination,
      pure: false,
      disableDefaultPlugins: false,
    })
    expect(origin?.spec).toBe(pathToFileURL(path.join(harness, "dist/index.js")).href)
    expect(await Bun.file(path.join(harness, "dist/skill/example/SKILL.md")).exists()).toBe(true)
    expect(await Bun.file(path.join(destination, "package.json")).json()).toEqual(manifest)
    expect(await Bun.file(path.join(destination, "deveco.jsonc")).exists()).toBe(false)
    expect(await Bun.file(marker).exists()).toBe(false)
    if (typeof origin?.spec !== "string") throw new Error("Missing bundled Harness")
    const resolved = await PluginLoader.resolve({ spec: origin.spec, options: undefined, deprecated: false }, "server")
    if (!resolved.ok) throw new Error(`Failed to resolve bundled Harness: ${resolved.stage}`)
    const loaded = await PluginLoader.load(resolved.value)
    if (!loaded.ok) throw loaded.error
    expect(loaded.value.mod.default).toMatchObject({ id: BuiltinHarness.ID })
  })

  test("a missing or mismatched source archive never falls back to npm", async () => {
    await using tmp = await tmpdir()
    const archive = path.join(tmp.path, "harness.tgz")
    const file = Bun.file(path.join(tmp.path, "studio/package.json"))
    const name = "@deveco/deveco-harness"
    const manifest = JSON.stringify({
      name: "@deveco/deveco-code-windows-x64",
      private: true,
      dependencies: { [name]: "1.0.0" },
    })
    await file.write(manifest)
    const bundle = () => bundleBuiltinPlugins(path.join(tmp.path, "studio"), "win32-x64", archive)
    await expect(bundle()).rejects.toThrow("Missing local Harness archive")
    await Bun.write(path.join(tmp.path, "package/package.json"), JSON.stringify({ name, version: "0.9.0" }))
    await $`tar -czf ${archive} -C ${tmp.path} package`
    await expect(bundle()).rejects.toThrow(`Expected ${name}@1.0.0`)
    expect(await file.text()).toBe(manifest)
  })

  test("rejects a test dependency on a production platform package before installation", async () => {
    await using tmp = await tmpdir()
    await Bun.write(
      path.join(tmp.path, "package.json"),
      JSON.stringify({
        name: "@deveco/deveco-code-windows-x64",
        dependencies: { "@deveco-test/deveco-harness": "1.0.0" },
      }),
    )
    await expect(bundleBuiltinPlugins(tmp.path, "win32-x64", path.join(tmp.path, "harness.tgz"))).rejects.toThrow(
      "Missing @deveco/deveco-harness version",
    )
  })
})
