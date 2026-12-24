import { describe, expect, test } from "bun:test"
import { spawnSync } from "node:child_process"
import { createHash } from "node:crypto"
import fs from "node:fs"
import os from "node:os"
import path from "node:path"
import { deflateSync } from "node:zlib"

// Offline regression tests for figma-asset-check.mjs. The tests build small
// synthetic Figma Full runs (temporary directories only) and invoke the real
// script through its CLI. They never use the network or touch real projects.

const SCRIPT = path.resolve(
  import.meta.dir,
  "../../resources/skills/hmos-design-to-arkts/scripts/figma-asset-check.mjs",
)

const FILE_KEY = "TestFileKey123"
const NODE_ID = "10:20"
const ROOT_X = 120
const ROOT_Y = 80
const ROOT_W = 100
const ROOT_H = 100
const SCALE = 2

const A = "a".repeat(32)
const B = "b".repeat(32)
const C = "c".repeat(32)
const W = "d".repeat(32)
const P = "e".repeat(32)
const Q = "f".repeat(32)
const X = "1".repeat(32)
const Y = "2".repeat(32)
const Z = "3".repeat(32)

type Rgb = [number, number, number]
type Rgba = [number, number, number, number]
type Box = [number, number, number, number]
type Json = Record<string, unknown>

type ReportItem = {
  action: string
  nodeId?: string
  box?: number[]
  reason?: string
  currentRef?: string
  bestRef?: string
  source?: string
  sourceKind?: string
  mae?: number
  currentMae?: number
  gap?: number
  inferred?: boolean
  [key: string]: unknown
}

type Report = {
  status: string
  reason?: string
  checked: number
  skippedNodes: number
  items: ReportItem[]
}

type Manifest = {
  designSource?: string
  nodeId?: string
  figmaFileKey?: string
  fileKey?: string
  screenshots: {
    reference: {
      path?: string
      scale: number
      width?: number
      height?: number
    }
  }
  [key: string]: unknown
}

type FixtureState = {
  designSource: string
  variant: string
}

const gray = (value: number): Rgb => [value, value, value]

function runScript(runDir: string) {
  const result = spawnSync("node", [SCRIPT, "--run-dir", runDir], {
    encoding: "utf8",
    windowsHide: true,
  })
  if (result.error) throw result.error
  return result
}

type ScriptResult = ReturnType<typeof runScript>

function parseReport(result: ScriptResult): Report {
  if (result.error) throw result.error
  if (result.status !== 0) {
    throw new Error(`script failed (${result.status}): ${result.stderr}`)
  }
  return JSON.parse(result.stdout) as Report
}

function recommends(report: Report): ReportItem[] {
  return report.items.filter((item) => item.action === "recommend")
}

function againstRecommended(report: Report, expectedReason?: string) {
  expect(recommends(report)).toEqual([])
  if (expectedReason) {
    expect(report.items.map((item) => item.reason)).toContain(expectedReason)
  }
}

function slotItem(report: Report, nodeId = "1:2"): ReportItem {
  const items = report.items.filter((item) => item.nodeId === nodeId)
  expect(items.length).toBe(1)
  return items[0]
}

function withTemp<T>(fn: (tmp: string) => T): T {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "figma-asset-check-"))
  try {
    return fn(tmp)
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true })
  }
}

// ---------------------------------------------------------------------------
// Minimal PNG writer for synthetic fixtures (RGBA/RGB/palette+tRNS)
// ---------------------------------------------------------------------------

const PNG_SIGNATURE = Buffer.from([137, 80, 78, 71, 13, 10, 26, 10])

const CRC_TABLE = (() => {
  const table = new Uint32Array(256)
  for (let n = 0; n < 256; n += 1) {
    let value = n
    for (let k = 0; k < 8; k += 1) {
      value = value & 1 ? 0xedb88320 ^ (value >>> 1) : value >>> 1
    }
    table[n] = value >>> 0
  }
  return table
})()

function crc32(buf: Buffer): number {
  let value = 0xffffffff
  for (const byte of buf) {
    value = (CRC_TABLE[(value ^ byte) & 0xff] ^ (value >>> 8)) >>> 0
  }
  return (value ^ 0xffffffff) >>> 0
}

function chunk(type: string, data: Buffer): Buffer {
  const typeBuf = Buffer.from(type, "ascii")
  const length = Buffer.alloc(4)
  length.writeUInt32BE(data.length, 0)
  const body = Buffer.concat([typeBuf, data])
  const crc = Buffer.alloc(4)
  crc.writeUInt32BE(crc32(body), 0)
  return Buffer.concat([length, body, crc])
}

function encodePng(
  width: number,
  height: number,
  colorType: number,
  raw: Buffer,
  extraChunks: Buffer[] = [],
): Buffer {
  const ihdr = Buffer.alloc(13)
  ihdr.writeUInt32BE(width, 0)
  ihdr.writeUInt32BE(height, 4)
  ihdr[8] = 8
  ihdr[9] = colorType
  ihdr[10] = 0
  ihdr[11] = 0
  ihdr[12] = 0
  return Buffer.concat([
    PNG_SIGNATURE,
    chunk("IHDR", ihdr),
    ...extraChunks,
    chunk("IDAT", deflateSync(raw)),
    chunk("IEND", Buffer.alloc(0)),
  ])
}

function solidRgbPng(width: number, height: number, color: Rgb): Buffer {
  const rowSize = 1 + width * 3
  const raw = Buffer.alloc(rowSize * height)
  for (let y = 0; y < height; y += 1) {
    const row = y * rowSize
    raw[row] = 0
    for (let x = 0; x < width; x += 1) {
      const target = row + 1 + x * 3
      raw[target] = color[0]
      raw[target + 1] = color[1]
      raw[target + 2] = color[2]
    }
  }
  return encodePng(width, height, 2, raw)
}

function solidRgbaPng(width: number, height: number, color: Rgba): Buffer {
  const rowSize = 1 + width * 4
  const raw = Buffer.alloc(rowSize * height)
  for (let y = 0; y < height; y += 1) {
    const row = y * rowSize
    raw[row] = 0
    for (let x = 0; x < width; x += 1) {
      const target = row + 1 + x * 4
      raw[target] = color[0]
      raw[target + 1] = color[1]
      raw[target + 2] = color[2]
      raw[target + 3] = color[3]
    }
  }
  return encodePng(width, height, 6, raw)
}

function rgbaPngFromData(width: number, height: number, data: Uint8Array): Buffer {
  const rowSize = 1 + width * 4
  const raw = Buffer.alloc(rowSize * height)
  for (let y = 0; y < height; y += 1) {
    const row = y * rowSize
    raw[row] = 0
    Buffer.from(data.buffer, data.byteOffset + y * width * 4, width * 4).copy(raw, row + 1)
  }
  return encodePng(width, height, 6, raw)
}

function palettePng(
  width: number,
  height: number,
  indices: Uint8Array,
  palette: Rgb[],
  transparency?: number[],
): Buffer {
  const rowSize = 1 + width
  const raw = Buffer.alloc(rowSize * height)
  for (let y = 0; y < height; y += 1) {
    const row = y * rowSize
    raw[row] = 0
    for (let x = 0; x < width; x += 1) raw[row + 1 + x] = indices[y * width + x]
  }
  const paletteData = Buffer.from(palette.flat())
  const extra = [chunk("PLTE", paletteData)]
  if (transparency) extra.push(chunk("tRNS", Buffer.from(transparency)))
  return encodePng(width, height, 3, raw, extra)
}

// ---------------------------------------------------------------------------
// Fixture
// ---------------------------------------------------------------------------

const REF_W = ROOT_W * SCALE
const REF_H = ROOT_H * SCALE

function imgSrc(fixture: Fixture, ref: string): string {
  return `.figma-to-code/cache/assets/${FILE_KEY}/${fixture.nodeDir}/figma_image_${ref}.png`
}

function writeJsx(fixture: Fixture, body: string) {
  fs.writeFileSync(
    path.join(fixture.run, "source", "figma", "page.jsx"),
    `<div>\n${body}\n</div>\n`,
    "utf8",
  )
}

class Fixture {
  nodeId: string
  nodeDir: string
  run: string
  cacheDir: string
  children: Json[] = []
  jsxEntries: string[] = []
  reference: Uint8Array
  state: FixtureState = { designSource: "figma", variant: "full" }
  manifest: Manifest
  rootBbox = { x: ROOT_X, y: ROOT_Y, width: ROOT_W, height: ROOT_H }
  degraded: Json | null = null
  identity: Json | null = null
  extraFiles: Record<string, string | Buffer> = {}

  constructor(tmp: string, nodeId: string = NODE_ID) {
    this.nodeId = nodeId
    this.nodeDir = nodeId.replaceAll(":", "_")
    this.run = path.join(tmp, "run")
    fs.mkdirSync(path.join(this.run, "source", "figma", "assets"), { recursive: true })
    this.cacheDir = path.join(
      this.run,
      "source",
      "figma",
      ".figma-to-code",
      "cache",
      "assets",
      FILE_KEY,
      this.nodeDir,
    )
    fs.mkdirSync(this.cacheDir, { recursive: true })
    this.reference = new Uint8Array(REF_W * REF_H * 3).fill(255)
    this.manifest = {
      designSource: "figma",
      nodeId,
      figmaFileKey: FILE_KEY,
      screenshots: {
        reference: {
          path: "source/figma/reference-screenshot.png",
          scale: SCALE,
          width: REF_W,
          height: REF_H,
        },
      },
    }
  }

  assetPath(ref: string, ext = "png"): string {
    return path.join(this.run, "source", "figma", "assets", `figma_image_${ref}.${ext}`)
  }

  addAsset(ref: string, color: Rgb, ext = "png"): string {
    const file = this.assetPath(ref, ext)
    fs.writeFileSync(file, solidRgbPng(40, 40, color))
    return file
  }

  addAssetBuffer(ref: string, buffer: Buffer, ext = "png"): string {
    const file = this.assetPath(ref, ext)
    fs.writeFileSync(file, buffer)
    return file
  }

  addAssetBytes(ref: string, data: Buffer, ext = "png"): string {
    const file = this.assetPath(ref, ext)
    fs.writeFileSync(file, data)
    return file
  }

  addCacheCopy(ref: string, color: Rgb): string {
    const file = path.join(this.cacheDir, `figma_image_${ref}.png`)
    fs.writeFileSync(file, solidRgbPng(40, 40, color))
    return file
  }

  drawRegion(box: Box, color: Rgb) {
    const [x, y, w, h] = box
    const left = Math.round(x * SCALE)
    const top = Math.round(y * SCALE)
    const right = Math.round((x + w) * SCALE) - 1
    const bottom = Math.round((y + h) * SCALE) - 1
    for (let py = top; py <= bottom; py += 1) {
      for (let px = left; px <= right; px += 1) {
        if (px < 0 || py < 0 || px >= REF_W || py >= REF_H) continue
        const target = (py * REF_W + px) * 3
        this.reference[target] = color[0]
        this.reference[target + 1] = color[1]
        this.reference[target + 2] = color[2]
      }
    }
  }

  addImageNode(
    nodeId: string,
    box: Box,
    refs: string[],
    options: {
      nodeType?: string
      visible?: boolean
      opacity?: number
      fillOpacity?: number
      cornerRadius?: number
      scaleMode?: string
    } = {},
  ): Json {
    const node: Json = {
      id: nodeId,
      name: nodeId,
      type: options.nodeType ?? "RECTANGLE",
      absoluteBoundingBox: {
        x: ROOT_X + box[0],
        y: ROOT_Y + box[1],
        width: box[2],
        height: box[3],
      },
      visible: options.visible ?? true,
      opacity: options.opacity ?? 1,
      relativeTransform: [
        [1, 0, 0],
        [0, 1, 0],
      ],
      fills: refs.map((ref) => ({
        type: "IMAGE",
        visible: true,
        opacity: options.fillOpacity ?? 1,
        scaleMode: options.scaleMode ?? "FILL",
        blendMode: "NORMAL",
        imageRef: ref,
      })),
      children: [],
    }
    if (options.cornerRadius !== undefined) node.cornerRadius = options.cornerRadius
    this.children.push(node)
    return node
  }

  addSolidNode(nodeId: string, box: Box, color: Rgb, options: { visible?: boolean } = {}): Json {
    const node: Json = {
      id: nodeId,
      name: nodeId,
      type: "RECTANGLE",
      absoluteBoundingBox: {
        x: ROOT_X + box[0],
        y: ROOT_Y + box[1],
        width: box[2],
        height: box[3],
      },
      visible: options.visible ?? true,
      opacity: 1,
      relativeTransform: [
        [1, 0, 0],
        [0, 1, 0],
      ],
      fills: [
        {
          type: "SOLID",
          visible: true,
          opacity: 1,
          color: { r: color[0] / 255, g: color[1] / 255, b: color[2] / 255, a: 1 },
        },
      ],
      children: [],
    }
    this.children.push(node)
    return node
  }

  addRawNode(node: Json): Json {
    this.children.push(node)
    return node
  }

  addJsxRefs(...refs: string[]) {
    this.jsxEntries.push(...refs)
  }

  rootDocument(): Json {
    return {
      id: this.nodeId,
      name: "root",
      type: "FRAME",
      absoluteBoundingBox: this.rootBbox,
      clipsContent: true,
      visible: true,
      opacity: 1,
      relativeTransform: [
        [1, 0, 0],
        [0, 1, 0],
      ],
      fills: [
        {
          type: "SOLID",
          visible: true,
          opacity: 1,
          color: { r: 1, g: 1, b: 1, a: 1 },
        },
      ],
      children: this.children,
    }
  }

  referencePng(): Buffer {
    const rowSize = 1 + REF_W * 3
    const raw = Buffer.alloc(rowSize * REF_H)
    for (let y = 0; y < REF_H; y += 1) {
      const row = y * rowSize
      raw[row] = 0
      Buffer.from(
        this.reference.buffer,
        this.reference.byteOffset + y * REF_W * 3,
        REF_W * 3,
      ).copy(raw, row + 1)
    }
    return encodePng(REF_W, REF_H, 2, raw)
  }

  write(cacheNames?: string[] | null) {
    fs.mkdirSync(path.join(this.run, "source", "figma", "assets"), { recursive: true })
    fs.mkdirSync(this.cacheDir, { recursive: true })
    fs.writeFileSync(
      path.join(this.run, "source", "figma", "reference-screenshot.png"),
      this.referencePng(),
    )
    const writeJson = (target: string, value: unknown) => {
      fs.mkdirSync(path.dirname(target), { recursive: true })
      fs.writeFileSync(target, `${JSON.stringify(value, null, 2)}\n`, "utf8")
    }
    writeJson(path.join(this.run, "workflow-state.json"), this.state)
    writeJson(path.join(this.run, "inputs-manifest.json"), this.manifest)
    const jsx = this.jsxEntries
      .map((ref) => `<img src="${imgSrc(this, ref)}" />`)
      .join("\n")
    fs.writeFileSync(
      path.join(this.run, "source", "figma", "page.jsx"),
      `<div>\n${jsx}\n</div>\n`,
      "utf8",
    )
    const names = cacheNames ?? ["figma_node_test.json"]
    for (const name of names) {
      const target = path.join(this.cacheDir, name)
      fs.mkdirSync(this.cacheDir, { recursive: true })
      fs.writeFileSync(
        target,
        JSON.stringify({ nodes: { [this.nodeId]: { document: this.rootDocument() } } }),
        "utf8",
      )
    }
    if (this.identity !== null) {
      writeJson(path.join(this.run, "source", "figma", "target-page-identity.json"), this.identity)
    }
    if (this.degraded !== null) {
      writeJson(path.join(this.run, "stage2", "component-vision-analysis.json"), this.degraded)
    }
    for (const [relativePath, data] of Object.entries(this.extraFiles)) {
      const target = path.join(this.run, ...relativePath.split("/"))
      fs.mkdirSync(path.dirname(target), { recursive: true })
      if (typeof data === "string") fs.writeFileSync(target, data, "utf8")
      else fs.writeFileSync(target, data)
    }
  }
}

function snapshotHashes(root: string): Record<string, string> {
  const result: Record<string, string> = {}
  const walk = (directory: string) => {
    for (const entry of fs.readdirSync(directory, { withFileTypes: true })) {
      const full = path.join(directory, entry.name)
      if (entry.isDirectory()) walk(full)
      else if (entry.isFile()) {
        const rel = path.relative(root, full).replaceAll("\\", "/")
        result[rel] = createHash("sha256").update(fs.readFileSync(full)).digest("hex")
      }
    }
  }
  walk(root)
  return result
}

function baselineJsxFixture(tmp: string, nodeId = "1:2"): Fixture {
  const fixture = new Fixture(tmp)
  fixture.addAsset(A, gray(100))
  fixture.addAsset(B, gray(0))
  fixture.drawRegion([10, 10, 30, 30], gray(0))
  fixture.addImageNode(nodeId, [10, 10, 30, 30], [A, B])
  fixture.addJsxRefs(A)
  fixture.write()
  return fixture
}

function oneNode(
  tmp: string,
  colors: Record<string, Rgb>,
  refs: string[],
  jsxRefs: string[],
  region: Rgb,
  options: Parameters<Fixture["addImageNode"]>[3] = {},
): Fixture {
  const fixture = new Fixture(tmp)
  for (const [ref, color] of Object.entries(colors)) fixture.addAsset(ref, color)
  fixture.drawRegion([10, 10, 30, 30], region)
  fixture.addImageNode("node", [10, 10, 30, 30], refs, options)
  fixture.addJsxRefs(...jsxRefs)
  fixture.write()
  return fixture
}

const symlinkSupported = (() => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "figma-asset-symlink-"))
  try {
    const target = path.join(dir, "target.txt")
    fs.writeFileSync(target, "x")
    fs.symlinkSync(target, path.join(dir, "link.txt"))
    return true
  } catch {
    return false
  } finally {
    fs.rmSync(dir, { recursive: true, force: true })
  }
})()

describe("figma asset check", () => {
  test("first and second layer and only wrong current", () => {
    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addAsset(A, gray(100))
      fixture.addAsset(B, gray(0))
      fixture.drawRegion([10, 10, 30, 30], gray(0))
      fixture.addImageNode("node-first-layer-wrong", [10, 10, 30, 30], [A, B])
      fixture.drawRegion([50, 10, 30, 30], gray(0))
      fixture.addImageNode("node-second-layer-wrong", [50, 10, 30, 30], [B, A])
      fixture.drawRegion([10, 50, 30, 30], gray(100))
      fixture.addImageNode("node-current-correct", [10, 50, 30, 30], [B, A])
      fixture.addJsxRefs(A)
      fixture.write()

      const report = parseReport(runScript(fixture.run))
      expect(report.status).toBe("ok")
      const items = recommends(report)
      expect(items.map((item) => item.nodeId).sort()).toEqual([
        "node-first-layer-wrong",
        "node-second-layer-wrong",
      ])
      for (const item of items) {
        expect(item.currentRef).toBe(A)
        expect(item.bestRef).toBe(B)
        expect(item.reason).toBe("multi_fill")
        expect(item.inferred).toBe(true)
        expect(item.mae!).toBeLessThanOrEqual(10)
        expect(item.gap!).toBeGreaterThanOrEqual(15)
        expect(item.source!.startsWith("source/figma/assets/")).toBe(true)
        expect(item.source!.endsWith(`figma_image_${B}.png`)).toBe(true)
      }
      const boxes = Object.fromEntries(items.map((item) => [item.nodeId, item.box]))
      expect(boxes["node-first-layer-wrong"]).toEqual([10, 10, 30, 30])
      expect(boxes["node-second-layer-wrong"]).toEqual([50, 10, 30, 30])
      expect(report.items.map((item) => item.nodeId)).toEqual([
        "node-first-layer-wrong",
        "node-second-layer-wrong",
      ])
    })
  })

  test("same image in two slots only recommends wrong slot", () => {
    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addAsset(X, gray(40))
      fixture.addAsset(Z, gray(0))
      fixture.drawRegion([10, 10, 30, 30], gray(40))
      fixture.addImageNode("slot-correct", [10, 10, 30, 30], [X])
      fixture.drawRegion([50, 10, 30, 30], gray(0))
      fixture.addImageNode("slot-wrong", [50, 10, 30, 30], [X, Z])
      fixture.addJsxRefs(X, X)
      fixture.write()

      const report = parseReport(runScript(fixture.run))
      const items = recommends(report)
      expect(items.map((item) => item.nodeId)).toEqual(["slot-wrong"])
      expect(items[0].currentRef).toBe(X)
      expect(items[0].bestRef).toBe(Z)
      expect(report.items.some((item) => item.nodeId === "slot-correct")).toBe(false)
    })
  })

  test("legal reuse is silent", () => {
    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addAsset(X, gray(40))
      fixture.drawRegion([10, 10, 30, 30], gray(40))
      fixture.drawRegion([50, 10, 30, 30], gray(40))
      fixture.addImageNode("reuse-one", [10, 10, 30, 30], [X])
      fixture.addImageNode("reuse-two", [50, 10, 30, 30], [X])
      fixture.addJsxRefs(X, X)
      fixture.write()

      const report = parseReport(runScript(fixture.run))
      expect(report.status).toBe("ok")
      expect(report.items).toEqual([])
    })
  })

  const lowConfidenceCases: Array<{
    name: string
    colors: Record<string, Rgb>
    refs: string[]
    jsxRefs: string[]
    region: Rgb
    reason: string
    options: Parameters<Fixture["addImageNode"]>[3]
  }> = [
    {
      name: "best-poor",
      colors: { [W]: gray(100), [P]: gray(50), [Q]: gray(60) },
      refs: [W, P, Q],
      jsxRefs: [W],
      region: gray(0),
      reason: "best_poor",
      options: {},
    },
    {
      name: "small-gain",
      colors: { [W]: gray(10), [P]: gray(0), [Q]: gray(30) },
      refs: [W, P, Q],
      jsxRefs: [W],
      region: gray(0),
      reason: "small_gain",
      options: {},
    },
    {
      name: "small-gap",
      colors: { [W]: gray(100), [P]: gray(5), [Q]: gray(12) },
      refs: [W, P, Q],
      jsxRefs: [W],
      region: gray(0),
      reason: "small_gap",
      options: {},
    },
    {
      name: "current-ambiguous",
      colors: { [A]: gray(0), [B]: gray(100) },
      refs: [A, B],
      jsxRefs: [A, B],
      region: gray(0),
      reason: "current_unresolved",
      options: {},
    },
    {
      name: "semi-transparent",
      colors: { [A]: gray(100), [B]: gray(0) },
      refs: [A, B],
      jsxRefs: [A],
      region: gray(0),
      reason: "semi_transparent",
      options: { opacity: 0.5 },
    },
  ]

  for (const entry of lowConfidenceCases) {
    test(`low confidence: ${entry.name} never recommends`, () => {
      withTemp((tmp) => {
        const report = parseReport(
          runScript(oneNode(tmp, entry.colors, entry.refs, entry.jsxRefs, entry.region, entry.options).run),
        )
        againstRecommended(report, entry.reason)
      })
    })
  }

  test("reference region occluded does not recommend", () => {
    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addAsset(A, gray(100))
      fixture.addAsset(B, gray(0))
      fixture.drawRegion([10, 10, 30, 30], gray(0))
      fixture.addImageNode("node", [10, 10, 30, 30], [A, B])
      fixture.addSolidNode("overlay", [10, 10, 30, 16], gray(255))
      fixture.addJsxRefs(A)
      fixture.write()

      const report = parseReport(runScript(fixture.run))
      againstRecommended(report, "occluded")
    })
  })

  test("partial out of bounds does not recommend", () => {
    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addAsset(A, gray(100))
      fixture.addAsset(B, gray(0))
      fixture.drawRegion([80, 10, 20, 30], gray(0))
      fixture.addImageNode("node", [80, 10, 30, 30], [A, B])
      fixture.addJsxRefs(A)
      fixture.write()

      const report = parseReport(runScript(fixture.run))
      againstRecommended(report, "out_of_bounds")
    })
  })

  test("one wrong image never guesses across nodes", () => {
    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addAsset(X, gray(200))
      fixture.addAsset(Y, gray(0))
      fixture.drawRegion([10, 10, 30, 30], gray(0))
      fixture.addImageNode("only-wrong", [10, 10, 30, 30], [X])
      fixture.drawRegion([50, 10, 30, 30], gray(0))
      fixture.addImageNode("good-other-node", [50, 10, 30, 30], [Y])
      fixture.addJsxRefs(X, Y)
      fixture.write()

      const report = parseReport(runScript(fixture.run))
      againstRecommended(report, "poor_match")
      expect(report.items.map((item) => item.nodeId)).toEqual(["only-wrong"])
      expect(report.items[0].action).toBe("review")
    })
  })

  test("hidden parent and transparent fill are excluded", () => {
    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addAsset(X, gray(0))
      fixture.drawRegion([10, 10, 30, 30], gray(0))
      const child: Json = {
        id: "hidden-child",
        name: "hidden-child",
        type: "RECTANGLE",
        absoluteBoundingBox: {
          x: ROOT_X + 10,
          y: ROOT_Y + 10,
          width: 30,
          height: 30,
        },
        fills: [
          {
            type: "IMAGE",
            visible: true,
            opacity: 1,
            scaleMode: "FILL",
            imageRef: X,
          },
        ],
      }
      fixture.addRawNode({
        id: "hidden-parent",
        name: "hidden-parent",
        type: "FRAME",
        absoluteBoundingBox: {
          x: ROOT_X + 10,
          y: ROOT_Y + 10,
          width: 30,
          height: 30,
        },
        visible: false,
        children: [child],
      })
      fixture.drawRegion([50, 10, 30, 30], gray(0))
      fixture.addImageNode("transparent-fill", [50, 10, 30, 30], [X], { fillOpacity: 0 })
      fixture.drawRegion([10, 50, 30, 30], gray(0))
      fixture.addImageNode("transparent-node", [10, 50, 30, 30], [X], { opacity: 0 })
      fixture.addJsxRefs(X)
      fixture.write()

      const report = parseReport(runScript(fixture.run))
      expect(report.status).toBe("ok")
      expect(report.items).toEqual([])
      expect(report.checked).toBe(0)
    })
  })

  test("no image nodes returns ok", () => {
    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addSolidNode("solid", [10, 10, 30, 30], gray(120))
      fixture.write()
      const report = parseReport(runScript(fixture.run))
      expect(report.status).toBe("ok")
      expect(report.items).toEqual([])
      expect(report.checked).toBe(0)
    })
  })

  for (const [name, createMissing] of [
    ["absent", false],
    ["empty", true],
  ] as const) {
    test(`missing candidate (${name}) is review only`, () => {
      withTemp((tmp) => {
        const fixture = new Fixture(tmp)
        fixture.addAsset(X, gray(200))
        if (createMissing) fixture.addAssetBytes(Y, Buffer.alloc(0))
        fixture.drawRegion([10, 10, 30, 30], gray(0))
        fixture.addImageNode("node", [10, 10, 30, 30], [X, Y])
        fixture.addJsxRefs(X)
        fixture.write()

        const report = parseReport(runScript(fixture.run))
        againstRecommended(report, "missing_candidate")
      })
    })
  }

  test("corrupt candidate is skipped safely", () => {
    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addAsset(X, gray(100))
      fixture.addAssetBytes(Y, Buffer.from("not an image at all"))
      fixture.drawRegion([10, 10, 30, 30], gray(0))
      fixture.addImageNode("node", [10, 10, 30, 30], [X, Y])
      fixture.addJsxRefs(X)
      fixture.write()

      const report = parseReport(runScript(fixture.run))
      againstRecommended(report, "candidate_unreadable")
    })
  })

  test("target mismatch, missing cache, invalid size and paths", () => {
    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addAsset(X, gray(0))
      fixture.drawRegion([10, 10, 30, 30], gray(0))
      fixture.addImageNode("node", [10, 10, 30, 30], [X])
      fixture.addJsxRefs(X)
      fixture.identity = { fileKey: "DifferentKey", nodeId: NODE_ID }
      fixture.write()
      const report = parseReport(runScript(fixture.run))
      expect(report.status).toBe("skipped")
      expect(report.reason).toBe("target_mismatch")
    })

    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addAsset(X, gray(0))
      fixture.drawRegion([10, 10, 30, 30], gray(0))
      fixture.addImageNode("node", [10, 10, 30, 30], [X])
      fixture.addJsxRefs(X)
      fixture.write([])
      const report = parseReport(runScript(fixture.run))
      expect(report.status).toBe("skipped")
      expect(report.reason).toBe("cache_missing")
    })

    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.rootBbox = { x: ROOT_X, y: ROOT_Y, width: 0, height: ROOT_H }
      fixture.write()
      const report = parseReport(runScript(fixture.run))
      expect(report.status).toBe("skipped")
      expect(report.reason).toBe("invalid_root_size")
    })

    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addAsset(X, gray(0))
      fixture.addImageNode("zero-size", [10, 10, 0, 30], [X])
      fixture.addJsxRefs(X)
      fixture.write()
      const report = parseReport(runScript(fixture.run))
      expect(report.status).toBe("ok")
      expect(report.items).toEqual([])
    })

    withTemp((tmp) => {
      const outside = path.join(tmp, "outside.png")
      fs.writeFileSync(outside, solidRgbPng(REF_W, REF_H, gray(0)))
      const fixture = new Fixture(tmp)
      fixture.addAsset(A, gray(100))
      fixture.addAsset(B, gray(0))
      fixture.drawRegion([10, 10, 30, 30], gray(0))
      fixture.addImageNode("node", [10, 10, 30, 30], [A, B])
      fixture.addJsxRefs(A)
      fixture.manifest.screenshots.reference.path = "../outside.png"
      fixture.write()
      const report = parseReport(runScript(fixture.run))
      expect(report.status).toBe("skipped")
      expect(report.reason).toBe("reference_unavailable")
    })

    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addAsset(A, gray(100))
      fixture.addAsset(B, gray(0))
      fixture.drawRegion([10, 10, 30, 30], gray(0))
      fixture.addImageNode("node", [10, 10, 30, 30], [A, B])
      fixture.addJsxRefs(A)
      fixture.write()
      fs.writeFileSync(
        path.join(fixture.run, "source", "figma", "reference-screenshot.png"),
        solidRgbPng(100, 100, gray(0)),
      )
      const report = parseReport(runScript(fixture.run))
      expect(report.status).toBe("skipped")
      expect(report.reason).toBe("reference_mismatch")
    })

    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addAsset(A, gray(100))
      fixture.addAsset(B, gray(0))
      fixture.drawRegion([10, 10, 30, 30], gray(0))
      fixture.addImageNode("node", [10, 10, 30, 30], [A, B])
      fixture.addJsxRefs(A)
      fixture.manifest.screenshots.reference = {
        path: "source/figma/component-recognition-screenshot.png",
        scale: 1,
        width: ROOT_W,
        height: ROOT_H,
      }
      fixture.write()
      fs.writeFileSync(
        path.join(fixture.run, "source", "figma", "component-recognition-screenshot.png"),
        solidRgbPng(ROOT_W, ROOT_H, gray(0)),
      )
      const report = parseReport(runScript(fixture.run))
      expect(report.status).toBe("skipped")
      expect(report.reason).toBe("reference_mismatch")
    })

    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addAsset(X, gray(0))
      fixture.addImageNode("node", [10, 10, 30, 30], [X])
      fixture.addJsxRefs(X)
      fixture.manifest.figmaFileKey = "../evil"
      fixture.write()
      const report = parseReport(runScript(fixture.run))
      expect(report.status).toBe("skipped")
      expect(report.reason).toBe("invalid_target")
    })
  })

  test.skipIf(!symlinkSupported)("symlinked candidate escaping asset dir is ignored", () => {
    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addAsset(A, gray(100))
      const outside = path.join(tmp, "outside.png")
      fs.writeFileSync(outside, solidRgbPng(40, 40, gray(0)))
      const link = fixture.assetPath(B)
      fs.symlinkSync(outside, link)
      fixture.drawRegion([10, 10, 30, 30], gray(0))
      fixture.addImageNode("node", [10, 10, 30, 30], [A, B])
      fixture.addJsxRefs(A)
      fixture.write()

      const report = parseReport(runScript(fixture.run))
      againstRecommended(report, "missing_candidate")
    })
  })

  test("duplicate candidates and conflicts do not guess", () => {
    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addAsset(A, gray(100))
      fixture.addAsset(B, gray(0))
      fixture.addCacheCopy(B, gray(0))
      fixture.drawRegion([10, 10, 30, 30], gray(0))
      fixture.addImageNode("node", [10, 10, 30, 30], [A, B])
      fixture.addJsxRefs(A)
      fixture.write()

      const report = parseReport(runScript(fixture.run))
      const items = recommends(report)
      expect(items.length).toBe(1)
      expect(items[0].bestRef).toBe(B)
      expect(items[0].source!.startsWith("source/figma/assets/")).toBe(true)
    })

    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addAsset(A, gray(100))
      fixture.addAsset(B, gray(0))
      fixture.addCacheCopy(B, gray(200))
      fixture.drawRegion([10, 10, 30, 30], gray(0))
      fixture.addImageNode("node", [10, 10, 30, 30], [A, B])
      fixture.addJsxRefs(A)
      fixture.write()

      const report = parseReport(runScript(fixture.run))
      againstRecommended(report, "missing_candidate")
    })

    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      const refs = [A, B, C, W, P, Q, X]
      for (const ref of refs) fixture.addAsset(ref, gray(0))
      fixture.drawRegion([10, 10, 30, 30], gray(0))
      fixture.addImageNode("too-many-refs", [10, 10, 30, 30], refs)
      fixture.addJsxRefs(A)
      fixture.write()

      const report = parseReport(runScript(fixture.run))
      expect(report.status).toBe("ok")
      expect(report.items).toEqual([])
      expect(report.skippedNodes).toBeGreaterThanOrEqual(1)
    })
  })

  test("non figma, fast and degraded are skipped", () => {
    const cases: Array<{ name: string; state: FixtureState; degraded: Json | null; reason: string }> = [
      {
        name: "pixso",
        state: { designSource: "pixso", variant: "full" },
        degraded: null,
        reason: "not_figma_full",
      },
      {
        name: "fast",
        state: { designSource: "figma", variant: "fast" },
        degraded: null,
        reason: "not_figma_full",
      },
      {
        name: "degraded",
        state: { designSource: "figma", variant: "full" },
        degraded: { schemaVersion: 2, status: "degraded" },
        reason: "degraded_vision_evidence",
      },
    ]
    for (const entry of cases) {
      withTemp((tmp) => {
        const fixture = new Fixture(tmp)
        fixture.state = entry.state
        fixture.degraded = entry.degraded
        fixture.addAsset(A, gray(100))
        fixture.addAsset(B, gray(0))
        fixture.drawRegion([10, 10, 30, 30], gray(0))
        fixture.addImageNode("node", [10, 10, 30, 30], [A, B])
        fixture.addJsxRefs(A)
        fixture.write()
        const report = parseReport(runScript(fixture.run))
        expect(report.status).toBe("skipped")
        expect(report.reason).toBe(entry.reason)
        expect(report.items).toEqual([])
      })
    }
  })

  test("script is read only and output is stable", () => {
    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addAsset(A, gray(100))
      fixture.addAsset(B, gray(0))
      fixture.drawRegion([10, 10, 30, 30], gray(0))
      fixture.addImageNode("node", [10, 10, 30, 30], [A, B])
      fixture.addJsxRefs(A)
      fixture.write()
      const before = snapshotHashes(fixture.run)
      const first = runScript(fixture.run)
      const second = runScript(fixture.run)
      const after = snapshotHashes(fixture.run)
      expect(first.status).toBe(0)
      expect(second.status).toBe(0)
      expect(first.stdout).toBe(second.stdout)
      expect(after).toEqual(before)
      expect(recommends(parseReport(first)).length).toBe(1)
    })
  })

  const transparentCases: Array<{ name: string; png: () => Buffer }> = [
    {
      name: "rgba-zero",
      png: () => solidRgbaPng(40, 40, [0, 0, 0, 0]),
    },
    {
      name: "rgba-half",
      png: () => solidRgbaPng(40, 40, [0, 0, 0, 128]),
    },
    {
      name: "palette-transparent",
      png: () =>
        palettePng(40, 40, new Uint8Array(40 * 40), [gray(0), gray(255)], [0]),
    },
  ]
  for (const entry of transparentCases) {
    test(`transparent candidate blocks recommendation: ${entry.name}`, () => {
      withTemp((tmp) => {
        const fixture = new Fixture(tmp)
        fixture.addAsset(A, gray(100))
        fixture.addAssetBuffer(B, entry.png())
        fixture.drawRegion([10, 10, 30, 30], gray(0))
        fixture.addImageNode("1:2", [10, 10, 30, 30], [A, B])
        fixture.addJsxRefs(A)
        fixture.write()

        const report = parseReport(runScript(fixture.run))
        expect(recommends(report)).toEqual([])
        const item = slotItem(report)
        expect(item.action).toBe("review")
        expect(item.reason).toBe("transparent_candidate")
      })
    })
  }

  test("opaque RGBA candidate still recommends", () => {
    withTemp((tmp) => {
      const fixture = new Fixture(tmp)
      fixture.addAsset(A, gray(100))
      fixture.addAssetBuffer(B, solidRgbaPng(40, 40, [0, 0, 0, 255]))
      fixture.drawRegion([10, 10, 30, 30], gray(0))
      fixture.addImageNode("1:2", [10, 10, 30, 30], [A, B])
      fixture.addJsxRefs(A)
      fixture.write()

      const report = parseReport(runScript(fixture.run))
      const items = recommends(report)
      expect(items.length).toBe(1)
      expect(items[0].action).toBe("recommend")
      expect(items[0].currentRef).toBe(A)
      expect(items[0].bestRef).toBe(B)
      expect(items[0].currentMae).toBe(100)
      expect(items[0].mae).toBe(0)
    })
  })

  for (const order of ["round-first", "rect-first"] as const) {
    test(`transparent pixels outside only the round mask: ${order}`, () => {
      withTemp((tmp) => {
        const fixture = new Fixture(tmp)
        fixture.addAsset(A, gray(100))
        const data = new Uint8Array(60 * 60 * 4)
        for (let i = 0; i < 60 * 60; i += 1) {
          data[i * 4] = 0
          data[i * 4 + 1] = 0
          data[i * 4 + 2] = 0
          data[i * 4 + 3] = 255
        }
        for (let y = 0; y < 4; y += 1) {
          for (let x = 0; x < 4; x += 1) {
            data[(y * 60 + x) * 4 + 3] = 0
          }
        }
        fixture.addAssetBuffer(B, rgbaPngFromData(60, 60, data))
        fixture.drawRegion([10, 10, 30, 30], gray(0))
        fixture.drawRegion([50, 10, 30, 30], gray(0))
        const addRound = () =>
          fixture.addImageNode("round-slot", [10, 10, 30, 30], [A, B], { nodeType: "ELLIPSE" })
        const addRect = () => fixture.addImageNode("rect-slot", [50, 10, 30, 30], [A, B])
        if (order === "round-first") {
          addRound()
          addRect()
        } else {
          addRect()
          addRound()
        }
        fixture.addJsxRefs(A)
        fixture.write()

        const report = parseReport(runScript(fixture.run))
        const items = recommends(report)
        expect(items.map((item) => item.nodeId)).toEqual(["round-slot"])
        expect(items[0].bestRef).toBe(B)
        expect(items[0].mae!).toBeLessThanOrEqual(10)
        expect(items[0].currentMae).toBe(100)
        const rectItem = slotItem(report, "rect-slot")
        expect(rectItem.action).toBe("review")
        expect(rectItem.reason).toBe("transparent_candidate")
      })
    })
  }

  const prefixCases: Array<{ name: string; body: (fixture: Fixture) => string }> = [
    {
      name: "prefix-ambiguous",
      body: (fixture) =>
        `<img data-node-id="1:20" src="${imgSrc(fixture, A)}" />\n` +
        `<img data-node-id="1:3" src="${imgSrc(fixture, B)}" />`,
    },
    {
      name: "alt-only",
      body: (fixture) =>
        `<img alt="1:2" src="${imgSrc(fixture, A)}" />\n` +
        `<img src="${imgSrc(fixture, B)}" />`,
    },
    {
      name: "title-only",
      body: (fixture) =>
        `<img title="1:2" src="${imgSrc(fixture, A)}" />\n` +
        `<img src="${imgSrc(fixture, B)}" />`,
    },
  ]
  for (const entry of prefixCases) {
    test(`jsx non-marker evidence: ${entry.name}`, () => {
      withTemp((tmp) => {
        const fixture = baselineJsxFixture(tmp)
        writeJsx(fixture, entry.body(fixture))
        const report = parseReport(runScript(fixture.run))
        expect(recommends(report)).toEqual([])
        const item = slotItem(report)
        expect(item.action).toBe("review")
        expect(item.reason).toBe("current_unresolved")
      })
    })
  }

  test("jsx exact data-node-id markers", () => {
    withTemp((tmp) => {
      const fixture = baselineJsxFixture(tmp)
      writeJsx(
        fixture,
        `<img data-node-id="1:2" src="${imgSrc(fixture, A)}" />\n` +
          `<img data-node-id="1:20" src="${imgSrc(fixture, B)}" />`,
      )
      const report = parseReport(runScript(fixture.run))
      const items = recommends(report)
      expect(items.length).toBe(1)
      expect(items[0].currentRef).toBe(A)
      expect(items[0].bestRef).toBe(B)
      expect(items[0].inferred).toBe(false)
    })

    withTemp((tmp) => {
      const fixture = baselineJsxFixture(tmp)
      writeJsx(
        fixture,
        `<img data-node-id = '1:2' src = '${imgSrc(fixture, A)}' />\n` +
          `<img data-node-id = '1:20' src = '${imgSrc(fixture, B)}' />`,
      )
      const report = parseReport(runScript(fixture.run))
      const items = recommends(report)
      expect(items.length).toBe(1)
      expect(items[0].currentRef).toBe(A)
      expect(items[0].bestRef).toBe(B)
      expect(items[0].inferred).toBe(false)
    })

    withTemp((tmp) => {
      const targetId = "I10:8;10:2"
      const fixture = baselineJsxFixture(tmp, targetId)
      writeJsx(
        fixture,
        `<img data-node-id="${targetId}" src="${imgSrc(fixture, A)}" />\n` +
          `<img data-node-id="I20:8;10:2" src="${imgSrc(fixture, B)}" />`,
      )
      const report = parseReport(runScript(fixture.run))
      const items = recommends(report)
      expect(items.length).toBe(1)
      expect(items[0].currentRef).toBe(A)
      expect(items[0].bestRef).toBe(B)
      expect(items[0].inferred).toBe(false)
    })

    withTemp((tmp) => {
      const fixture = baselineJsxFixture(tmp)
      const report = parseReport(runScript(fixture.run))
      const items = recommends(report)
      expect(items.length).toBe(1)
      expect(items[0].currentRef).toBe(A)
      expect(items[0].bestRef).toBe(B)
      expect(items[0].inferred).toBe(true)
    })
  })

  const conflictCases: Array<{ name: string; body: (fixture: Fixture) => string }> = [
    {
      name: "two-refs",
      body: (fixture) =>
        `<img data-node-id="1:2" src="${imgSrc(fixture, A)}" />\n` +
        `<img data-node-id="1:2" src="${imgSrc(fixture, B)}" />`,
    },
    {
      name: "missing-src",
      body: (fixture) =>
        '<img data-node-id="1:2" />\n' +
        `<img data-node-id="1:20" src="${imgSrc(fixture, A)}" />`,
    },
    {
      name: "dynamic-src",
      body: (fixture) =>
        '<img data-node-id="1:2" src={picA} />\n' +
        `<img data-node-id="1:20" src="${imgSrc(fixture, A)}" />`,
    },
    {
      name: "dynamic-src-after-arrow-handler",
      body: (fixture) =>
        '<img onClick={() => open()} data-node-id="1:2" src={picA} />\n' +
        `<img data-node-id="1:20" src="${imgSrc(fixture, A)}" />`,
    },
    {
      name: "dynamic-src-after-title-with-gt",
      body: (fixture) =>
        '<img title="A > B" data-node-id="1:2" src={picA} />\n' +
        `<img data-node-id="1:20" src="${imgSrc(fixture, A)}" />`,
    },
    {
      name: "ref-not-candidate",
      body: (fixture) =>
        `<img data-node-id="1:2" src="${imgSrc(fixture, C)}" />\n` +
        `<img data-node-id="1:20" src="${imgSrc(fixture, A)}" />`,
    },
  ]
  for (const entry of conflictCases) {
    test(`jsx marker conflicts and unparseable sources: ${entry.name}`, () => {
      withTemp((tmp) => {
        const fixture = baselineJsxFixture(tmp)
        writeJsx(fixture, entry.body(fixture))
        const report = parseReport(runScript(fixture.run))
        expect(recommends(report)).toEqual([])
        const item = slotItem(report)
        expect(item.action).toBe("review")
        expect(item.reason).toBe("current_unresolved")
      })
    })
  }

  for (const color of [0, 30] as const) {
    test(`page cache candidate source fields: gray ${color}`, () => {
      withTemp((tmp) => {
        const fixture = new Fixture(tmp)
        fixture.addAsset(A, gray(100))
        fixture.addCacheCopy(B, gray(color))
        fixture.drawRegion([10, 10, 30, 30], gray(0))
        fixture.addImageNode("1:2", [10, 10, 30, 30], [A, B])
        fixture.addJsxRefs(A)
        fixture.write()

        const result = runScript(fixture.run)
        const report = parseReport(result)
        expect(result.stdout).not.toContain(FILE_KEY)
        expect(result.stdout).not.toContain(".figma-to-code")
        expect(result.stdout).not.toContain("cache/")
        const item = slotItem(report)
        expect(item.action).toBe(color === 0 ? "recommend" : "review")
        expect(item.currentRef).toBe(A)
        expect(item.bestRef).toBe(B)
        expect(item.currentMae).toBe(100)
        expect(item.mae).toBe(color)
        expect(item.sourceKind).toBe("page_cache")
        expect(item.source).toBe(`figma_image_${B}.png`)
      })
    })
  }
})
