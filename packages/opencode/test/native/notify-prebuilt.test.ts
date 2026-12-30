import { describe, expect, test } from "bun:test"
import { readdirSync, statSync } from "node:fs"
import path from "node:path"

// native/notify/prebuilt is committed and shipped as-is. The two packaging
// pipelines verify it against SHA256SUMS, but only at release time; running the
// same check as a test makes a rebuilt-but-unrecorded binary fail on the PR.
const prebuilt = path.resolve(import.meta.dir, "../../../..", "native", "notify", "prebuilt")
const shipped = ["darwin/libnotify_shim.dylib", "win32-x64/notify_shim.dll"]

async function recordedHashes(): Promise<Map<string, string>> {
  const lines = (await Bun.file(path.join(prebuilt, "SHA256SUMS")).text()).split(/\r?\n/)
  return new Map(
    lines.flatMap((line) => {
      const [hash, file] = line.trim().split(/\s+/)
      return hash && file ? ([[file, hash.toLowerCase()]] as const) : []
    }),
  )
}

describe("prebuilt notification shims", () => {
  test("SHA256SUMS records exactly the shipped binaries", async () => {
    expect([...(await recordedHashes()).keys()].sort()).toEqual(shipped)
  })

  test("prebuilt contains only the recorded files", () => {
    const files = (readdirSync(prebuilt, { recursive: true }) as string[])
      .map((file) => file.split(path.sep).join("/"))
      .filter((file) => file !== "SHA256SUMS" && statSync(path.join(prebuilt, file)).isFile())
      .sort()
    expect(files).toEqual([...shipped].sort())
  })

  test("every recorded hash matches the committed binary", async () => {
    for (const [file, hash] of await recordedHashes()) {
      const actual = new Bun.CryptoHasher("sha256")
        .update(await Bun.file(path.join(prebuilt, file)).bytes())
        .digest("hex")
      expect(actual, file).toBe(hash)
    }
  })
})
