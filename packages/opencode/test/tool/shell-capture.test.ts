import { afterAll, beforeAll, describe, expect, test } from "bun:test"
import { fileURLToPath } from "node:url"
import { Parser, Language } from "web-tree-sitter"
import { analyzeShellFileCapture } from "../../src/tool/shell-capture"

function resolveWasm(asset: string) {
  if (asset.startsWith("file://")) return fileURLToPath(asset)
  if (asset.startsWith("/") || /^[a-z]:/i.test(asset)) return asset
  return fileURLToPath(new URL(asset, import.meta.url))
}

let bash: Parser
let powershell: Parser

beforeAll(async () => {
  const treeWasm = (await import("web-tree-sitter/tree-sitter.wasm" as string, { with: { type: "wasm" } })).default
  await Parser.init({
    locateFile() {
      return resolveWasm(treeWasm)
    },
  })
  const bashWasm = (await import("tree-sitter-bash/tree-sitter-bash.wasm" as string, { with: { type: "wasm" } }))
    .default
  const powershellWasm = (
    await import("tree-sitter-powershell/tree-sitter-powershell.wasm" as string, { with: { type: "wasm" } })
  ).default
  bash = new Parser()
  bash.setLanguage(await Language.load(resolveWasm(bashWasm)))
  powershell = new Parser()
  powershell.setLanguage(await Language.load(resolveWasm(powershellWasm)))
})

afterAll(() => {
  bash.delete()
  powershell.delete()
})

function operations(command: string, ps: boolean) {
  const tree = (ps ? powershell : bash).parse(command)
  expect(tree).toBeDefined()
  try {
    return analyzeShellFileCapture(tree!.rootNode, ps)
  } finally {
    tree!.delete()
  }
}

describe("shell file capture analysis", () => {
  test("recognizes PowerShell literal file writes", () => {
    expect(operations('Add-Content -LiteralPath "src\\created.txt" -Value @("line 4","line 5")', true)).toEqual([
      { type: "write", pathRaw: "src\\created.txt" },
    ])
    expect(operations('Set-Content -Path "a b.txt" -Value "x"', true)).toEqual([{ type: "write", pathRaw: "a b.txt" }])
    expect(operations('"x" | Out-File -FilePath out.txt -Append', true)).toEqual([
      { type: "write", pathRaw: "out.txt" },
    ])
  })

  test("recognizes PowerShell output redirections", () => {
    expect(operations('"x" > out.txt', true)).toEqual([{ type: "write", pathRaw: "out.txt" }])
    expect(operations('"x" >> out.txt', true)).toEqual([{ type: "write", pathRaw: "out.txt" }])
    expect(operations('"x" 2> err.txt', true)).toEqual([{ type: "write", pathRaw: "err.txt" }])
  })

  test("recognizes PowerShell file copy, move, delete, and file creation", () => {
    expect(operations("Copy-Item -Path a.txt -Destination b.txt", true)).toEqual([
      { type: "copy", sourceRaw: "a.txt", destinationRaw: "b.txt" },
    ])
    expect(operations("Move-Item a.txt b.txt", true)).toEqual([
      { type: "move", sourceRaw: "a.txt", destinationRaw: "b.txt" },
    ])
    expect(operations("Remove-Item -LiteralPath a.txt -Force", true)).toEqual([{ type: "delete", pathRaw: "a.txt" }])
    expect(operations("New-Item -ItemType File -Path created.txt", true)).toEqual([
      { type: "write", pathRaw: "created.txt" },
    ])
  })

  test("recognizes supported pipeline write targets", () => {
    expect(operations("Get-Content input.txt | Set-Content output.txt", true)).toEqual([
      { type: "write", pathRaw: "output.txt" },
    ])
    expect(operations("Get-Content input.txt | Add-Content output.txt", true)).toEqual([
      { type: "write", pathRaw: "output.txt" },
    ])
  })

  test("skips uncertain PowerShell paths and operations", () => {
    const commands = [
      "Set-Content $path value",
      'Set-Content "dir\\*.txt" value',
      "Set-Content (Join-Path $pwd file.txt) value",
      "$path = 'file.txt'; Set-Content $path value",
      "Remove-Item -Recurse target",
      "Copy-Item -Recurse source destination",
      "New-Item -ItemType Directory -Path directory",
      '"x" > $null',
      '"x" 2>&1',
      "cd sub; Add-Content file.txt value",
      "Start-Job { Set-Content file.txt value }",
      "Set-Content -WhatIf file.txt value",
      "Set-Content file.txt value &",
      "Set-Content '~/out.txt' 'hi'",
      'Out-File "~/out.txt"',
    ]
    for (const command of commands) expect(operations(command, true)).toEqual([])
  })

  test("recognizes Bash redirections and explicit file commands", () => {
    expect(operations("echo hello > output.txt", false)).toEqual([{ type: "write", pathRaw: "output.txt" }])
    expect(operations("echo hello >> output.txt", false)).toEqual([{ type: "write", pathRaw: "output.txt" }])
    expect(operations("cat input.txt | grep hello > output.txt", false)).toEqual([
      { type: "write", pathRaw: "output.txt" },
    ])
    expect(operations("echo hello > /tmp/output.txt", false)).toEqual([{ type: "write", pathRaw: "/tmp/output.txt" }])
    expect(operations("echo hello > '~/literal.txt'", false)).toEqual([
      { type: "write", pathRaw: "~/literal.txt" },
    ])
    expect(operations("printf x | tee -a a.txt b.txt", false)).toEqual([
      { type: "write", pathRaw: "a.txt" },
      { type: "write", pathRaw: "b.txt" },
    ])
    expect(operations("sed -i 's/a/b/' file.txt", false)).toEqual([{ type: "write", pathRaw: "file.txt" }])
    expect(operations("cp source.txt destination.txt", false)).toEqual([
      { type: "copy", sourceRaw: "source.txt", destinationRaw: "destination.txt" },
    ])
    expect(operations("mv source.txt destination.txt", false)).toEqual([
      { type: "move", sourceRaw: "source.txt", destinationRaw: "destination.txt" },
    ])
    expect(operations("rm -f a.txt b.txt", false)).toEqual([
      { type: "delete", pathRaw: "a.txt" },
      { type: "delete", pathRaw: "b.txt" },
    ])
  })

  test("skips uncertain Bash paths, recursive operations, scripts, and background jobs", () => {
    const commands = [
      "echo x > $FILE",
      "echo x > ~",
      "echo x > ~/out.txt",
      "echo x > *.txt",
      "echo $(produce-name) > output.txt",
      "printf x | tee *.txt",
      "sed -i.bak 's/a/b/' file.txt",
      "rm -rf directory",
      "cp -r source destination",
      "bash script.sh > output.txt",
      "node build.js > output.txt",
      "sleep 10 & echo x > output.txt",
      "echo x > /dev/null",
    ]
    for (const command of commands) expect(operations(command, false)).toEqual([])
  })

  test("keeps controlled chains but skips calls mixed with unknown commands", () => {
    expect(operations("Set-Content a.txt 1; Add-Content a.txt 2", true)).toEqual([
      { type: "write", pathRaw: "a.txt" },
    ])
    expect(operations("Set-Content a.txt 1; Start-Sleep -Seconds 60", true)).toEqual([])
    expect(operations("printf x > a.txt && echo done", false)).toEqual([{ type: "write", pathRaw: "a.txt" }])
    expect(operations("printf x > a.txt && sleep 60", false)).toEqual([])
  })
})
