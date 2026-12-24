#!/usr/bin/env node
// Read-only local image-binding check for Figma Full runs.
//
// Usage:
//   node "<skillRoot>/scripts/figma-asset-check.mjs" --run-dir "<runDir>"
//
// The script never writes files, never runs JSX and never uses the network. It
// prints one short JSON document on stdout. `ok` means the check ran, `skipped`
// means the run/input is not applicable or insufficient; both exit 0. Invalid
// arguments or unexpected program errors exit non-zero.

import { spawnSync } from "node:child_process"
import { createHash } from "node:crypto"
import { readFileSync, readdirSync, realpathSync, statSync } from "node:fs"
import { basename, isAbsolute, join, relative } from "node:path"
import { inflateSync } from "node:zlib"

const MAX_ASSET_BYTES = 10 * 1024 * 1024
const MAX_PIXELS = 12_000_000
const MAX_SIDE = 16_384
const CACHE_SOURCE_BYTES = 48 * 1024 * 1024
const CACHE_RESIZED_BYTES = 32 * 1024 * 1024
const CACHE_MASK_BYTES = 16 * 1024 * 1024
const MAX_JPEG_PLANE_BYTES = 192 * 1024 * 1024
const PILLOW_IMAGE_TIMEOUT_MS = 2000
const PILLOW_RUN_BUDGET_MS = 4000
const PILLOW_PIL_IMPORT_EXIT = 3
const PILLOW_UNSUPPORTED_EXIT = 4
const PILLOW_LIMIT_EXIT = 5
const MAX_SLOTS = 24
const MAX_REFS_PER_SLOT = 6
const RECOMMEND_MAX_MAE = 10.0
const RECOMMEND_CURRENT_GAP = 20.0
const RECOMMEND_SECOND_GAP = 15.0
const SINGLE_MAE_REVIEW = 20.0
const ELLIPSE_INSET = 0.09
const RECT_INSET = 0.03
const OCCLUSION_RATIO = 0.15
const BOX_EPS = 0.5
const IMAGE_FILE_RE = /^figma_image_([0-9A-Fa-f]+)\.(png|jpe?g|webp|gif)$/i
const JSX_IMAGE_SOURCE = /figma_image_([0-9A-Fa-f]+)\.(?:png|jpe?g|webp|gif)/gi
const IMG_NODE_ID_ATTRS = new Set(["datanodeid", "datanode", "datafigmanodeid", "figmanodeid", "nodeid"])

class SkipRun extends Error {
  constructor(reason) {
    super(reason)
    this.reason = reason
  }
}

class TransparentCandidate extends Error {}

class UnsupportedImage extends Error {}

class ImageLimitExceeded extends Error {}

class DecoderUnavailable extends Error {}

class DecodeTimeout extends Error {}

const isNumber = (value) => typeof value === "number" && Number.isFinite(value)
const clamp = (value, lo, hi) => (value < lo ? lo : value > hi ? hi : value)
const clampRound = (value) => clamp(Math.round(value), 0, 255)

function checkDimensions(width, height) {
  if (
    !Number.isSafeInteger(width) ||
    !Number.isSafeInteger(height) ||
    width <= 0 ||
    height <= 0 ||
    width > MAX_SIDE ||
    height > MAX_SIDE ||
    width * height > MAX_PIXELS
  ) {
    throw new ImageLimitExceeded()
  }
}

function round2(value) {
  return Math.round(value * 100) / 100
}

function boxNumber(value) {
  const rounded = round2(value)
  return Math.abs(rounded - Math.round(rounded)) < 1e-9 ? Math.round(rounded) : rounded
}

function isFile(path) {
  try {
    return statSync(path).isFile()
  } catch {
    return false
  }
}

function isDir(path) {
  try {
    return statSync(path).isDirectory()
  } catch {
    return false
  }
}

function isInside(path, root) {
  try {
    const real = realpathSync(path)
    const realRoot = realpathSync(root)
    const rel = relative(realRoot, real)
    return rel === "" || (!rel.startsWith("..") && !isAbsolute(rel))
  } catch {
    return false
  }
}

function safeRelPath(root, rel) {
  if (typeof rel !== "string") return null
  const trimmed = rel.trim()
  if (!trimmed || trimmed.includes("\0")) return null
  if (isAbsolute(trimmed) || /^[A-Za-z]:/.test(trimmed)) return null
  const norm = trimmed.replaceAll("\\", "/")
  if (norm === ".." || norm.startsWith("../") || norm.includes("/../") || norm.endsWith("/..")) return null
  const full = join(root, ...norm.split("/"))
  return isInside(full, root) ? full : null
}

function readJson(path) {
  let raw = readFileSync(path, "utf8")
  if (raw.charCodeAt(0) === 0xfeff) raw = raw.slice(1)
  return JSON.parse(raw)
}

function sha256File(path) {
  return createHash("sha256").update(readFileSync(path)).digest("hex")
}

function bbox(node) {
  if (!node || typeof node !== "object") return null
  const bb = node.absoluteBoundingBox
  if (!bb || typeof bb !== "object") return null
  const { x, y, width, height } = bb
  if (![x, y, width, height].every(isNumber)) return null
  return [x, y, width, height]
}

function intervalOverlap(a0, a1, b0, b1) {
  return Math.max(0, Math.min(a1, b1) - Math.max(a0, b0))
}

function overlapArea(a, b) {
  return intervalOverlap(a[0], a[0] + a[2], b[0], b[0] + b[2]) * intervalOverlap(a[1], a[1] + a[3], b[1], b[1] + b[3])
}

function clipBox(box, clips) {
  if (!box) return null
  let [x, y, w, h] = box
  let x2 = x + w
  let y2 = y + h
  for (const [cx, cy, cw, ch] of clips) {
    x = Math.max(x, cx)
    y = Math.max(y, cy)
    x2 = Math.min(x2, cx + cw)
    y2 = Math.min(y2, cy + ch)
    if (x2 <= x || y2 <= y) return null
  }
  return [x, y, x2 - x, y2 - y]
}

function flatten(root) {
  const entries = []
  const rootBb = bbox(root)
  const rootX = rootBb ? rootBb[0] : 0
  const rootY = rootBb ? rootBb[1] : 0
  const stack = [{ node: root, parentHidden: false, parentOpacity: 1, ancestors: [], clips: [] }]
  while (stack.length) {
    const item = stack.pop()
    const node = item.node
    if (!node || typeof node !== "object") continue
    const visible = node.visible !== false
    let opacity = isNumber(node.opacity) ? node.opacity : 1
    if (opacity < 0) opacity = 0
    const hidden = item.parentHidden || !visible
    const effOpacity = item.parentOpacity * opacity
    const bb = bbox(node)
    const box = bb ? [bb[0] - rootX, bb[1] - rootY, bb[2], bb[3]] : null
    const index = entries.length
    entries.push({
      index,
      node,
      hidden,
      opacity: effOpacity,
      box,
      clips: item.clips,
      ancestors: item.ancestors,
    })
    let childClips = item.clips
    if (node.clipsContent === true && box && box[2] > 0 && box[3] > 0) childClips = [...item.clips, box]
    if (Array.isArray(node.children)) {
      for (let i = node.children.length - 1; i >= 0; i -= 1) {
        stack.push({
          node: node.children[i],
          parentHidden: hidden,
          parentOpacity: effOpacity,
          ancestors: [...item.ancestors, index],
          clips: childClips,
        })
      }
    }
  }
  return entries
}

function visibleImageRefs(entry) {
  if (entry.hidden || entry.opacity <= 1e-4) return []
  const fills = entry.node.fills
  if (!Array.isArray(fills)) return []
  const refs = []
  for (const fill of fills) {
    if (!fill || typeof fill !== "object" || fill.type !== "IMAGE") continue
    if (fill.visible === false) continue
    const fop = isNumber(fill.opacity) ? fill.opacity : 1
    if (fop <= 0) continue
    const ref = fill.imageRef
    if (typeof ref === "string" && ref && !refs.includes(ref)) refs.push(ref)
  }
  return refs
}

function unsupportedReason(entry) {
  const node = entry.node
  if (entry.opacity < 1 - 1e-6) return "semi_transparent"
  const blend = node.blendMode
  if (blend !== undefined && blend !== null && blend !== "NORMAL" && blend !== "PASS_THROUGH") return "semi_transparent"
  const transform = node.relativeTransform
  if (transform !== undefined && transform !== null) {
    const okMatrix =
      Array.isArray(transform) &&
      transform.length === 2 &&
      transform.every((row) => Array.isArray(row) && row.length === 3)
    if (!okMatrix) return "unsupported_transform"
    const a = transform[0][0]
    const b = transform[0][1]
    const c = transform[1][0]
    const d = transform[1][1]
    if (![a, b, c, d].every(isNumber)) return "unsupported_transform"
    if (Math.abs(a - 1) > 1e-4 || Math.abs(d - 1) > 1e-4 || Math.abs(b) > 1e-4 || Math.abs(c) > 1e-4)
      return "unsupported_transform"
  }
  const fills = Array.isArray(node.fills) ? node.fills : []
  let topImage = -1
  for (let i = 0; i < fills.length; i += 1) {
    const fill = fills[i]
    if (!fill || typeof fill !== "object" || fill.type !== "IMAGE") continue
    if (fill.visible === false) continue
    const fop = isNumber(fill.opacity) ? fill.opacity : 1
    if (fop <= 0) continue
    topImage = i
    if (fop < 1 - 1e-6) return "semi_transparent"
    if (fill.blendMode !== undefined && fill.blendMode !== null && fill.blendMode !== "NORMAL")
      return "semi_transparent"
    const scaleMode = fill.scaleMode
    if (scaleMode !== undefined && scaleMode !== null && scaleMode !== "FILL") return "unsupported_transform"
    if (fill.imageTransform !== undefined && fill.imageTransform !== null) return "unsupported_transform"
    if (fill.filters) return "unsupported_transform"
    if (fill.isMask === true) return "unsupported_transform"
  }
  if (topImage >= 0) {
    for (let i = topImage + 1; i < fills.length; i += 1) {
      const fill = fills[i]
      if (!fill || typeof fill !== "object" || fill.visible === false) continue
      const fop = isNumber(fill.opacity) ? fill.opacity : 1
      if (fop <= 0) continue
      if (fill.type === "IMAGE") continue
      return "unsupported_fill_overlay"
    }
  }
  return null
}

function paintAlpha(entry) {
  if (entry.hidden || entry.opacity <= 0.001 || !entry.box) return 0
  const fills = entry.node.fills
  if (!Array.isArray(fills)) return 0
  let best = 0
  for (const fill of fills) {
    if (!fill || typeof fill !== "object" || fill.visible === false) continue
    const fop = isNumber(fill.opacity) ? fill.opacity : 1
    if (fop <= 0) continue
    let alpha = fop * entry.opacity
    if (fill.type === "SOLID") {
      const color = fill.color
      if (color && typeof color === "object" && isNumber(color.a !== undefined ? color.a : 1))
        alpha *= color.a !== undefined ? color.a : 1
    }
    best = Math.max(best, Math.min(1, alpha))
  }
  return best
}

function boundsReason(entry, rootW, rootH) {
  const box = entry.box
  if (!box || box[2] <= 0 || box[3] <= 0) return "invalid_size"
  const [x, y, w, h] = box
  if (x < -BOX_EPS || y < -BOX_EPS || x + w > rootW + BOX_EPS || y + h > rootH + BOX_EPS)
    return "out_of_bounds"
  const visible = clipBox(box, entry.clips)
  if (!visible) return "clipped"
  const [vx, vy, vw, vh] = visible
  if (vw <= BOX_EPS || vh <= BOX_EPS) return "clipped"
  if (Math.abs(vx - x) > BOX_EPS || Math.abs(vy - y) > BOX_EPS || Math.abs(vw - w) > BOX_EPS || Math.abs(vh - h) > BOX_EPS)
    return "clipped"
  return null
}

function isRoundShape(node, box) {
  if (node.type === "ELLIPSE") return true
  const w = box[2]
  const h = box[3]
  if (Math.min(w, h) <= 0) return false
  const radius = node.cornerRadius
  if (isNumber(radius) && radius >= Math.min(w, h) / 2 - 0.5) return true
  const radii = node.rectangleCornerRadii
  if (Array.isArray(radii) && radii.length && radii.every(isNumber) && Math.min(...radii) >= Math.min(w, h) / 2 - 0.5)
    return true
  return false
}

function normalizeAttrName(name) {
  return name.toLowerCase().replaceAll("-", "").replaceAll("_", "")
}

function skipBraceExpr(text, start) {
  let depth = 0
  let i = start
  while (i < text.length) {
    const ch = text[i]
    if (ch === "'" || ch === '"' || ch === "`") {
      const quote = ch
      i += 1
      while (i < text.length) {
        if (text[i] === "\\") {
          i += 2
          continue
        }
        if (text[i] === quote) {
          i += 1
          break
        }
        i += 1
      }
      continue
    }
    if (ch === "{") depth += 1
    else if (ch === "}") {
      depth -= 1
      if (depth === 0) return i + 1
    }
    i += 1
  }
  return text.length
}

function parseImgAttributes(tag) {
  let body = tag.slice(0, 4).toLowerCase() === "<img" ? tag.slice(4) : tag
  body = body.trimEnd()
  if (body.endsWith(">")) body = body.slice(0, -1).trimEnd()
  if (body.endsWith("/")) body = body.slice(0, -1).trimEnd()
  const attrs = []
  let i = 0
  const n = body.length
  while (i < n) {
    while (i < n && /\s/.test(body[i])) i += 1
    if (i >= n) break
    if (body[i] === "{") {
      i = skipBraceExpr(body, i)
      continue
    }
    const start = i
    while (i < n && /[A-Za-z0-9_.:-]/.test(body[i])) i += 1
    if (i === start) {
      i += 1
      continue
    }
    const name = body.slice(start, i)
    while (i < n && /\s/.test(body[i])) i += 1
    let kind = "flag"
    let value = null
    if (i < n && body[i] === "=") {
      i += 1
      while (i < n && /\s/.test(body[i])) i += 1
      if (i >= n) {
        kind = "dynamic"
        value = ""
      } else if (body[i] === "'" || body[i] === '"') {
        const quote = body[i]
        i += 1
        const valueStart = i
        while (i < n && body[i] !== quote) i += 1
        value = body.slice(valueStart, i)
        kind = "static"
        if (i < n) i += 1
      } else if (body[i] === "{") {
        const valueStart = i
        i = skipBraceExpr(body, i)
        value = body.slice(valueStart, i)
        kind = "dynamic"
      } else {
        const valueStart = i
        while (i < n && !/\s/.test(body[i])) i += 1
        value = body.slice(valueStart, i)
        kind = value && !value.startsWith("{") ? "static" : "dynamic"
      }
    }
    attrs.push({ name, kind, value })
  }
  return attrs
}

function* iterImgTags(jsxText) {
  let i = 0
  const n = jsxText.length
  const lowered = jsxText.toLowerCase()
  while (true) {
    const start = lowered.indexOf("<img", i)
    if (start < 0) return
    const after = start + 4
    if (after < n && !(/\s/.test(jsxText[after]) || jsxText[after] === "/" || jsxText[after] === ">")) {
      i = after
      continue
    }
    let j = after
    let end = -1
    while (j < n) {
      const ch = jsxText[j]
      if (ch === "'" || ch === '"' || ch === "`") {
        const quote = ch
        j += 1
        while (j < n) {
          if (jsxText[j] === "\\") {
            j += 2
            continue
          }
          if (jsxText[j] === quote) {
            j += 1
            break
          }
          j += 1
        }
        continue
      }
      if (ch === "{") {
        j = skipBraceExpr(jsxText, j)
        continue
      }
      if (ch === ">") {
        end = j
        break
      }
      j += 1
    }
    if (end < 0) return
    yield jsxText.slice(start, end + 1)
    i = end + 1
  }
}

function markerRefs(jsxText, nodeId) {
  const refs = new Set()
  let matched = false
  let unparsed = false
  if (!nodeId) return { matched, refs, unparsed }
  for (const tag of iterImgTags(jsxText)) {
    const attrs = parseImgAttributes(tag)
    const nodeHit = attrs.some(
      (attr) =>
        IMG_NODE_ID_ATTRS.has(normalizeAttrName(attr.name)) &&
        attr.kind === "static" &&
        attr.value === nodeId,
    )
    if (!nodeHit) continue
    matched = true
    const srcAttrs = attrs.filter((attr) => normalizeAttrName(attr.name) === "src")
    if (!srcAttrs.length) {
      unparsed = true
      continue
    }
    for (const attr of srcAttrs) {
      if (attr.kind !== "static" || typeof attr.value !== "string") {
        unparsed = true
        continue
      }
      const found = [...attr.value.matchAll(JSX_IMAGE_SOURCE)].map((match) => match[1])
      if (!found.length) {
        unparsed = true
        continue
      }
      for (const ref of found) refs.add(ref)
    }
  }
  return { matched, refs, unparsed }
}

// ---------------------------------------------------------------------------
// Native image decoding (PNG + baseline JPEG)
// ---------------------------------------------------------------------------

const PNG_SIGNATURE = 0x89504e47

function decodePng(buffer) {
  if (buffer.length < 8 || buffer.readUInt32BE(0) !== PNG_SIGNATURE) throw new Error("not a PNG buffer")
  let offset = 8
  let width = 0
  let height = 0
  let bitDepth = 8
  let colorType = 6
  let interlace = 0
  let hasIhdr = false
  let palette = null
  let transparency = null
  const idat = []
  while (offset + 8 <= buffer.length) {
    const length = buffer.readUInt32BE(offset)
    if (offset + 8 + length + 4 > buffer.length) break
    const type = buffer.toString("ascii", offset + 4, offset + 8)
    const dataStart = offset + 8
    const data = buffer.subarray(dataStart, dataStart + length)
    if (type === "IHDR") {
      hasIhdr = true
      width = data.readUInt32BE(0)
      height = data.readUInt32BE(4)
      bitDepth = data[8]
      colorType = data[9]
      interlace = data[12]
      checkDimensions(width, height)
    } else if (type === "PLTE") {
      palette = data
    } else if (type === "tRNS") {
      transparency = data
    } else if (type === "IDAT") {
      idat.push(data)
    } else if (type === "IEND") {
      break
    }
    offset = dataStart + length + 4
  }
  if (!hasIhdr) throw new Error("PNG header is incomplete")
  if (interlace !== 0) throw new UnsupportedImage()
  if (bitDepth !== 8 && bitDepth !== 16) throw new UnsupportedImage()
  const channelCount = { 0: 1, 2: 3, 3: 1, 4: 2, 6: 4 }[colorType]
  if (!channelCount) throw new Error(`PNG color type ${colorType} is not supported`)
  const sampleBytes = bitDepth === 16 ? 2 : 1
  const bytesPerPixel = channelCount * sampleBytes
  const stride = width * bytesPerPixel
  const rawLength = (stride + 1) * height
  if (!Number.isSafeInteger(rawLength)) throw new ImageLimitExceeded()
  let raw
  try {
    raw = inflateSync(Buffer.concat(idat), { maxOutputLength: rawLength })
  } catch (error) {
    throw new Error("PNG image data is corrupt", { cause: error })
  }
  if (raw.length < rawLength) throw new Error("PNG image data is truncated")
  const out = Buffer.alloc(stride * height)
  let position = 0
  for (let y = 0; y < height; y += 1) {
    const filter = raw[position]
    position += 1
    const rowStart = y * stride
    const previousStart = rowStart - stride
    for (let x = 0; x < stride; x += 1) {
      const value = raw[position + x]
      const left = x >= bytesPerPixel ? out[rowStart + x - bytesPerPixel] : 0
      const up = y > 0 ? out[previousStart + x] : 0
      const upLeft = y > 0 && x >= bytesPerPixel ? out[previousStart + x - bytesPerPixel] : 0
      let decoded
      switch (filter) {
        case 0:
          decoded = value
          break
        case 1:
          decoded = value + left
          break
        case 2:
          decoded = value + up
          break
        case 3:
          decoded = value + ((left + up) >> 1)
          break
        case 4: {
          const p = left + up - upLeft
          const pa = Math.abs(p - left)
          const pb = Math.abs(p - up)
          const pc = Math.abs(p - upLeft)
          const predictor = pa <= pb && pa <= pc ? left : pb <= pc ? up : upLeft
          decoded = value + predictor
          break
        }
        default:
          throw new Error(`PNG scanline filter ${filter} is not supported`)
      }
      out[rowStart + x] = decoded & 0xff
    }
    position += stride
  }
  const pixelCount = width * height
  const rgb = new Uint8Array(pixelCount * 3)
  const hasAlpha = colorType === 4 || colorType === 6 || transparency !== null
  const alpha = hasAlpha ? new Uint8Array(pixelCount).fill(255) : null
  for (let i = 0; i < pixelCount; i += 1) {
    const base = i * bytesPerPixel
    let r
    let g
    let b
    let a = 255
    if (colorType === 2 || colorType === 6) {
      r = out[base]
      g = out[base + sampleBytes]
      b = out[base + sampleBytes * 2]
      if (colorType === 6) a = out[base + sampleBytes * 3]
    } else if (colorType === 0 || colorType === 4) {
      r = g = b = out[base]
      if (colorType === 4) a = out[base + sampleBytes]
    } else {
      const index = out[base]
      if (!palette || index * 3 + 2 >= palette.length) throw new Error("PNG palette entry is missing")
      r = palette[index * 3]
      g = palette[index * 3 + 1]
      b = palette[index * 3 + 2]
      if (transparency && index < transparency.length) a = transparency[index]
    }
    if (transparency !== null && (colorType === 0 || colorType === 2)) {
      if (colorType === 0 && transparency.length >= 2) {
        const key = transparency.readUInt16BE(0)
        if (r === (key & 0xff) && key < 256) a = 0
      } else if (colorType === 2 && transparency.length >= 6) {
        const kr = transparency.readUInt16BE(0)
        const kg = transparency.readUInt16BE(2)
        const kb = transparency.readUInt16BE(4)
        if (r === kr && g === kg && b === kb) a = 0
      }
    }
    rgb[i * 3] = r
    rgb[i * 3 + 1] = g
    rgb[i * 3 + 2] = b
    if (alpha) alpha[i] = a
  }
  return { width, height, rgb, alpha }
}

const JPEG_SOI = 0xd8
const ZIGZAG = [
  0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14,
  21, 28, 35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59, 52, 45, 38, 31, 39, 46, 53, 60,
  61, 54, 47, 55, 62, 63,
]
const IDCT_COS = (() => {
  const table = new Float64Array(64)
  for (let u = 0; u < 8; u += 1)
    for (let x = 0; x < 8; x += 1) table[u * 8 + x] = Math.cos(((2 * x + 1) * u * Math.PI) / 16)
  return table
})()
const IDCT_SCALE = (() => {
  const scale = new Float64Array(8)
  scale[0] = 1 / Math.SQRT2
  for (let i = 1; i < 8; i += 1) scale[i] = 1
  return scale
})()

function buildHuffman(bits, values) {
  const table = new Map()
  let code = 0
  let index = 0
  for (let length = 1; length <= 16; length += 1) {
    for (let i = 0; i < bits[length - 1]; i += 1) {
      table.set(`${length}:${code}`, values[index])
      index += 1
      code += 1
    }
    code <<= 1
  }
  return table
}

function decodeJpeg(buffer) {
  if (buffer[0] !== 0xff || buffer[1] !== JPEG_SOI) throw new Error("not a JPEG buffer")
  const quantTables = new Map()
  const huffmanTables = new Map()
  let frame = null
  let restartInterval = 0
  let adobeTransform = null
  let scan = null
  let orientation = 1
  let offset = 2
  while (offset < buffer.length) {
    while (offset < buffer.length && buffer[offset] !== 0xff) offset += 1
    while (offset < buffer.length && buffer[offset] === 0xff) offset += 1
    if (offset >= buffer.length) break
    const marker = buffer[offset]
    offset += 1
    if (marker === JPEG_SOI || marker === 0xd9) continue
    if (marker >= 0xd0 && marker <= 0xd7) continue
    if (offset + 2 > buffer.length) break
    const length = buffer.readUInt16BE(offset)
    if (offset + length > buffer.length) break
    const segment = buffer.subarray(offset + 2, offset + length)
    offset += length
    if (marker === 0xc0 || marker === 0xc1) {
      frame = { precision: segment[0], height: segment.readUInt16BE(1), width: segment.readUInt16BE(3), components: [] }
      const count = segment[5]
      for (let i = 0; i < count; i += 1) {
        const base = 6 + i * 3
        frame.components.push({
          id: segment[base],
          h: segment[base + 1] >> 4,
          v: segment[base + 1] & 15,
          quant: segment[base + 2],
        })
      }
    } else if (marker === 0xc2) {
      throw new UnsupportedImage()
    } else if (marker === 0xdb) {
      let cursor = 0
      while (cursor < segment.length) {
        const packed = segment[cursor]
        if (packed >> 4 !== 0) throw new UnsupportedImage()
        const table = new Uint16Array(64)
        for (let i = 0; i < 64; i += 1) table[i] = segment[cursor + 1 + i]
        quantTables.set(packed & 15, table)
        cursor += 65
      }
    } else if (marker === 0xc4) {
      let cursor = 0
      while (cursor < segment.length) {
        const packed = segment[cursor]
        const bits = segment.subarray(cursor + 1, cursor + 17)
        let total = 0
        for (let i = 0; i < 16; i += 1) total += bits[i]
        const values = segment.subarray(cursor + 17, cursor + 17 + total)
        huffmanTables.set(`${packed >> 4}:${packed & 15}`, buildHuffman(bits, values))
        cursor += 17 + total
      }
    } else if (marker === 0xe1) {
      if (segment.length >= 6 && segment.toString("latin1", 0, 5) === "Exif\0") {
        const found = readExifOrientation(segment)
        if (found) orientation = found
      }
    } else if (marker === 0xee) {
      if (segment.length >= 12 && segment.toString("latin1", 0, 5) === "Adobe") adobeTransform = segment[11]
    } else if (marker === 0xdd) {
      restartInterval = segment.readUInt16BE(0)
    } else if (marker === 0xda) {
      const components = []
      for (let i = 0; i < segment[0]; i += 1) {
        const base = 1 + i * 2
        components.push({ id: segment[base], dc: segment[base + 1] >> 4, ac: segment[base + 1] & 15 })
      }
      scan = { components, dataStart: offset }
      break
    }
  }
  if (!frame || !scan) throw new Error("JPEG frame or scan header is missing")
  checkDimensions(frame.width, frame.height)
  if (frame.precision !== 8) throw new UnsupportedImage()
  if (frame.components.length !== 1 && frame.components.length !== 3)
    throw new UnsupportedImage()
  if (scan.components.length !== frame.components.length)
    throw new UnsupportedImage()
  if (frame.components.some((component) => component.h < 1 || component.h > 2 || component.v < 1 || component.v > 2))
    throw new UnsupportedImage()
  if (adobeTransform === 0 && frame.components.length === 3)
    throw new UnsupportedImage()

  const bytes = []
  for (let i = scan.dataStart; i < buffer.length; i += 1) {
    if (buffer[i] !== 0xff) {
      bytes.push(buffer[i])
      continue
    }
    const next = buffer[i + 1]
    if (next === 0x00) {
      bytes.push(0xff)
      i += 1
      continue
    }
    if (next >= 0xd0 && next <= 0xd7) {
      i += 1
      continue
    }
    if (next === 0xff) continue
    break
  }
  const entropy = Uint8Array.from(bytes)
  let bitPosition = 0
  let restartPending = restartInterval
  const readBit = () => {
    if (bitPosition >= entropy.length * 8) throw new Error("JPEG entropy is truncated")
    const bit = (entropy[bitPosition >> 3] >> (7 - (bitPosition & 7))) & 1
    bitPosition += 1
    return bit
  }
  const readBits = (count) => {
    let value = 0
    for (let i = 0; i < count; i += 1) value = (value << 1) | readBit()
    return value
  }
  const decodeSymbol = (table) => {
    let code = 0
    for (let length = 1; length <= 16; length += 1) {
      code = (code << 1) | readBit()
      const symbol = table.get(`${length}:${code}`)
      if (symbol !== undefined) return symbol
    }
    throw new Error("JPEG Huffman code is invalid")
  }
  const extend = (value, bits) => (value < 1 << (bits - 1) ? value - (1 << bits) + 1 : value)
  const maxH = Math.max(...frame.components.map((component) => component.h))
  const maxV = Math.max(...frame.components.map((component) => component.v))
  const mcuColumns = Math.ceil(frame.width / (maxH * 8))
  const mcuRows = Math.ceil(frame.height / (maxV * 8))
  let totalPlaneBytes = 0
  for (const component of frame.components) {
    const rowWidth = mcuColumns * component.h * 8
    const rowHeight = mcuRows * component.v * 8
    const planeBytes = rowWidth * rowHeight * 8
    if (!Number.isSafeInteger(planeBytes)) throw new ImageLimitExceeded()
    totalPlaneBytes += planeBytes
    if (!Number.isSafeInteger(totalPlaneBytes) || totalPlaneBytes > MAX_JPEG_PLANE_BYTES) {
      throw new ImageLimitExceeded()
    }
  }
  for (const component of frame.components) {
    component.predictor = 0
    component.rowWidth = mcuColumns * component.h * 8
    component.rowHeight = mcuRows * component.v * 8
    component.plane = new Float64Array(component.rowWidth * component.rowHeight)
  }
  const componentById = new Map(frame.components.map((component) => [component.id, component]))
  const coefficients = new Float64Array(64)
  const intermediate = new Float64Array(64)
  const inverseDct = () => {
    for (let y = 0; y < 8; y += 1)
      for (let x = 0; x < 8; x += 1) {
        let sum = 0
        for (let u = 0; u < 8; u += 1) sum += IDCT_SCALE[u] * coefficients[y * 8 + u] * IDCT_COS[u * 8 + x]
        intermediate[y * 8 + x] = sum
      }
    for (let x = 0; x < 8; x += 1)
      for (let y = 0; y < 8; y += 1) {
        let sum = 0
        for (let v = 0; v < 8; v += 1) sum += IDCT_SCALE[v] * intermediate[v * 8 + x] * IDCT_COS[v * 8 + y]
        coefficients[y * 8 + x] = sum / 4
      }
    return coefficients
  }
  for (let mcuY = 0; mcuY < mcuRows; mcuY += 1) {
    for (let mcuX = 0; mcuX < mcuColumns; mcuX += 1) {
      if (restartInterval > 0) {
        if (restartPending === 0) {
          bitPosition = (bitPosition + 7) & ~7
          for (const component of frame.components) component.predictor = 0
          restartPending = restartInterval
        }
        restartPending -= 1
      }
      for (const scanComponent of scan.components) {
        const component = componentById.get(scanComponent.id)
        const dcTable = huffmanTables.get(`0:${scanComponent.dc}`)
        const acTable = huffmanTables.get(`1:${scanComponent.ac}`)
        const quant = quantTables.get(component.quant)
        if (!dcTable || !acTable || !quant) throw new Error("JPEG references a missing Huffman or quantization table")
        for (let blockY = 0; blockY < component.v; blockY += 1) {
          for (let blockX = 0; blockX < component.h; blockX += 1) {
            coefficients.fill(0)
            const dcLength = decodeSymbol(dcTable)
            if (dcLength > 0) component.predictor += extend(readBits(dcLength), dcLength)
            coefficients[0] = component.predictor * quant[0]
            for (let k = 1; k < 64; k += 1) {
              const symbol = decodeSymbol(acTable)
              if (symbol === 0) break
              const run = symbol >> 4
              const size = symbol & 15
              if (size === 0) {
                if (run !== 15) break
                k += 15
                continue
              }
              k += run
              if (k > 63) break
              coefficients[ZIGZAG[k]] = extend(readBits(size), size) * quant[k]
            }
            const samples = inverseDct()
            const originX = mcuX * component.h * 8 + blockX * 8
            const originY = mcuY * component.v * 8 + blockY * 8
            for (let y = 0; y < 8; y += 1) {
              const row = (originY + y) * component.rowWidth + originX
              for (let x = 0; x < 8; x += 1) component.plane[row + x] = samples[y * 8 + x] + 128
            }
          }
        }
      }
    }
  }
  const rgb = new Uint8Array(frame.width * frame.height * 3)
  const sample = (component, x, y) => {
    const sx = Math.min(component.rowWidth - 1, Math.floor((x * component.h) / maxH))
    const sy = Math.min(component.rowHeight - 1, Math.floor((y * component.v) / maxV))
    return component.plane[sy * component.rowWidth + sx]
  }
  const hasChroma = frame.components.length >= 3
  const lumaComponent = frame.components[0]
  const cbComponent = frame.components[1]
  const crComponent = frame.components[2]
  for (let y = 0; y < frame.height; y += 1) {
    for (let x = 0; x < frame.width; x += 1) {
      const Y = sample(lumaComponent, x, y)
      const Cb = hasChroma ? sample(cbComponent, x, y) - 128 : 0
      const Cr = hasChroma ? sample(crComponent, x, y) - 128 : 0
      const target = (y * frame.width + x) * 3
      rgb[target] = clamp(Y + 1.402 * Cr, 0, 255)
      rgb[target + 1] = clamp(Y - 0.344136 * Cb - 0.714136 * Cr, 0, 255)
      rgb[target + 2] = clamp(Y + 1.772 * Cb, 0, 255)
    }
  }
  const result = { width: frame.width, height: frame.height, rgb, alpha: null }
  return orientation === 1 ? result : orientImage(result, orientation)
}

function readExifOrientation(segment) {
  if (segment.length < 14 || segment.toString("latin1", 0, 5) !== "Exif\0") return 1
  const tiff = segment.subarray(6)
  if (tiff.length < 8) return 1
  const order = tiff.toString("latin1", 0, 2)
  if (order !== "II" && order !== "MM") return 1
  const little = order === "II"
  const u16 = (offset) => (little ? tiff.readUInt16LE(offset) : tiff.readUInt16BE(offset))
  const u32 = (offset) => (little ? tiff.readUInt32LE(offset) : tiff.readUInt32BE(offset))
  if (u16(2) !== 42) return 1
  const ifd = u32(4)
  if (ifd + 2 > tiff.length) return 1
  const count = u16(ifd)
  for (let i = 0; i < count; i += 1) {
    const entry = ifd + 2 + i * 12
    if (entry + 12 > tiff.length) break
    if (u16(entry) === 0x0112) {
      const value = u16(entry + 8)
      return value >= 1 && value <= 8 ? value : 1
    }
  }
  return 1
}

function orientImage(image, orientation) {
  if (orientation === 1) return image
  const { width: W, height: H, rgb, alpha } = image
  const swap = orientation >= 5
  const outW = swap ? H : W
  const outH = swap ? W : H
  const outRgb = new Uint8Array(outW * outH * 3)
  const outAlpha = alpha ? new Uint8Array(outW * outH) : null
  for (let y = 0; y < outH; y += 1) {
    for (let x = 0; x < outW; x += 1) {
      let sx
      let sy
      switch (orientation) {
        case 2:
          sx = W - 1 - x
          sy = y
          break
        case 3:
          sx = W - 1 - x
          sy = H - 1 - y
          break
        case 4:
          sx = x
          sy = H - 1 - y
          break
        case 5:
          sx = y
          sy = x
          break
        case 6:
          sx = y
          sy = H - 1 - x
          break
        case 7:
          sx = W - 1 - y
          sy = H - 1 - x
          break
        case 8:
          sx = W - 1 - y
          sy = x
          break
        default:
          sx = x
          sy = y
      }
      const source = (sy * W + sx) * 3
      const target = (y * outW + x) * 3
      outRgb[target] = rgb[source]
      outRgb[target + 1] = rgb[source + 1]
      outRgb[target + 2] = rgb[source + 2]
      if (outAlpha) outAlpha[y * outW + x] = alpha[sy * W + sx]
    }
  }
  return { width: outW, height: outH, rgb: outRgb, alpha: outAlpha }
}

function decodeNative(buffer) {
  if (buffer.length >= 8 && buffer.readUInt32BE(0) === PNG_SIGNATURE) return decodePng(buffer)
  if (buffer.length >= 2 && buffer[0] === 0xff && buffer[1] === JPEG_SOI) return decodeJpeg(buffer)
  if (
    buffer.length >= 12 &&
    buffer.toString("ascii", 0, 4) === "RIFF" &&
    buffer.toString("ascii", 8, 12) === "WEBP"
  ) {
    throw new UnsupportedImage()
  }
  if (buffer.length >= 6) {
    const signature = buffer.toString("ascii", 0, 6)
    if (signature === "GIF87a" || signature === "GIF89a") throw new UnsupportedImage()
  }
  throw new Error("unsupported image format")
}

const PILLOW_DECODE_SCRIPT = [
  "import sys, io, struct",
  "try:",
  "    from PIL import Image, ImageOps",
  "except Exception:",
  "    sys.exit(3)",
  "max_pixels = int(sys.argv[1])",
  "max_side = int(sys.argv[2])",
  "data = sys.stdin.buffer.read()",
  "try:",
  "    im = Image.open(io.BytesIO(data))",
  "except Image.DecompressionBombError:",
  "    sys.exit(5)",
  "except Exception:",
  "    sys.exit(2)",
  "if im.format not in (\"PNG\", \"JPEG\", \"WEBP\", \"GIF\"):",
  "    sys.exit(4)",
  "width, height = im.size",
  "if (not isinstance(width, int) or not isinstance(height, int)",
  "        or width <= 0 or height <= 0",
  "        or width > max_side or height > max_side",
  "        or width * height > max_pixels):",
  "    sys.exit(5)",
  "try:",
  "    frames = getattr(im, \"n_frames\", 1)",
  "except Exception:",
  "    sys.exit(2)",
  "if frames > 1:",
  "    sys.exit(4)",
  "try:",
  "    im.load()",
  "    im = ImageOps.exif_transpose(im)",
  "    rgba = im.convert(\"RGBA\")",
  "except Exception:",
  "    sys.exit(2)",
  "width, height = rgba.size",
  "if width > max_side or height > max_side or width * height > max_pixels:",
  "    sys.exit(5)",
  "out = rgba.tobytes()",
  "if len(out) != width * height * 4:",
  "    sys.exit(2)",
  "sys.stdout.buffer.write(struct.pack(\"<II\", width, height))",
  "sys.stdout.buffer.write(out)",
].join("\n")

const PILLOW_INTERPRETERS =
  process.platform === "win32"
    ? [
        { command: "python", args: [] },
        { command: "py", args: ["-3"] },
        { command: "python3", args: [] },
      ]
    : [
        { command: "python3", args: [] },
        { command: "python", args: [] },
      ]

const pillowState = {
  startedAt: null,
  available: null,
  unavailable: false,
}

function decodeWithPillow(buffer) {
  if (pillowState.unavailable) throw new DecoderUnavailable()
  const candidates = pillowState.available ? [pillowState.available] : PILLOW_INTERPRETERS
  for (const interpreter of candidates) {
    const now = Date.now()
    if (pillowState.startedAt === null) pillowState.startedAt = now
    const remaining = PILLOW_RUN_BUDGET_MS - (now - pillowState.startedAt)
    if (remaining < 1) throw new DecodeTimeout()
    const result = spawnSync(
      interpreter.command,
      [...interpreter.args, "-I", "-B", "-c", PILLOW_DECODE_SCRIPT, String(MAX_PIXELS), String(MAX_SIDE)],
      {
        input: buffer,
        maxBuffer: 8 + 4 * MAX_PIXELS,
        timeout: Math.min(PILLOW_IMAGE_TIMEOUT_MS, remaining),
        windowsHide: true,
        shell: false,
      },
    )
    if (result.error) {
      if (result.error.code === "ENOENT") continue
      if (result.error.code === "ETIMEDOUT") throw new DecodeTimeout()
      throw new Error("image decoder launch failed")
    }
    if (result.status === PILLOW_PIL_IMPORT_EXIT) continue
    pillowState.available = interpreter
    if (result.status === PILLOW_UNSUPPORTED_EXIT) throw new UnsupportedImage()
    if (result.status === PILLOW_LIMIT_EXIT) throw new ImageLimitExceeded()
    if (result.status !== 0) throw new Error("image decode failed")
    const out = result.stdout
    if (!Buffer.isBuffer(out) || out.length < 8) throw new Error("image decoder output invalid")
    const width = out.readUInt32LE(0)
    const height = out.readUInt32LE(4)
    checkDimensions(width, height)
    const expectedLength = 8 + 4 * width * height
    if (!Number.isSafeInteger(expectedLength) || out.length !== expectedLength) {
      throw new Error("image decoder output invalid")
    }
    const rgb = new Uint8Array(width * height * 3)
    const alpha = new Uint8Array(width * height)
    let allOpaque = true
    for (let i = 0; i < width * height; i += 1) {
      const source = 8 + i * 4
      rgb[i * 3] = out[source]
      rgb[i * 3 + 1] = out[source + 1]
      rgb[i * 3 + 2] = out[source + 2]
      alpha[i] = out[source + 3]
      if (alpha[i] !== 255) allOpaque = false
    }
    return { width, height, rgb, alpha: allOpaque ? null : alpha }
  }
  pillowState.unavailable = true
  throw new DecoderUnavailable()
}

function decodeImage(buffer) {
  try {
    return decodeNative(buffer)
  } catch (error) {
    if (!(error instanceof UnsupportedImage)) throw error
    return decodeWithPillow(buffer)
  }
}

// ---------------------------------------------------------------------------
// Resampling (Lanczos, center FILL) and masks
// ---------------------------------------------------------------------------

function sinc(x) {
  if (Math.abs(x) < 1e-8) return 1
  const px = Math.PI * x
  return Math.sin(px) / px
}

function lanczos(x) {
  if (Math.abs(x) >= 3) return 0
  return sinc(x) * sinc(x / 3)
}

function computeWeights(srcSpan, dstSize, offset, srcSize) {
  const scale = srcSpan / dstSize
  const filterScale = Math.max(1, scale)
  const support = 3 * filterScale
  const result = []
  for (let d = 0; d < dstSize; d += 1) {
    const center = offset + (d + 0.5) * scale
    let start = Math.ceil(center - support - 0.5)
    let end = Math.floor(center + support - 0.5)
    start = Math.max(0, start)
    end = Math.min(srcSize - 1, end)
    const indices = []
    const weights = []
    let total = 0
    for (let i = start; i <= end; i += 1) {
      const w = lanczos((i + 0.5 - center) / filterScale)
      if (w === 0) continue
      indices.push(i)
      weights.push(w)
      total += w
    }
    if (!indices.length) {
      const nearest = Math.min(srcSize - 1, Math.max(0, Math.floor(center)))
      indices.push(nearest)
      weights.push(1)
      total = 1
    }
    for (let i = 0; i < weights.length; i += 1) weights[i] /= total
    result.push({ indices, weights })
  }
  return result
}

function resampleHorizontal(data, sw, sh, channels, offset, span, dw) {
  const weights = computeWeights(span, dw, offset, sw)
  const out = new Uint8Array(dw * sh * channels)
  for (let y = 0; y < sh; y += 1) {
    const rowBase = y * sw * channels
    for (let x = 0; x < dw; x += 1) {
      const item = weights[x]
      const target = (y * dw + x) * channels
      for (let c = 0; c < channels; c += 1) {
        let value = 0
        for (let k = 0; k < item.indices.length; k += 1) {
          value += data[rowBase + item.indices[k] * channels + c] * item.weights[k]
        }
        out[target + c] = clampRound(value)
      }
    }
  }
  return out
}

function resampleVertical(data, w, sh, channels, offset, span, dh) {
  const weights = computeWeights(span, dh, offset, sh)
  const out = new Uint8Array(w * dh * channels)
  for (let y = 0; y < dh; y += 1) {
    const item = weights[y]
    for (let x = 0; x < w; x += 1) {
      const target = (y * w + x) * channels
      for (let c = 0; c < channels; c += 1) {
        let value = 0
        for (let k = 0; k < item.indices.length; k += 1) {
          value += data[(item.indices[k] * w + x) * channels + c] * item.weights[k]
        }
        out[target + c] = clampRound(value)
      }
    }
  }
  return out
}

function fitBox(sw, sh, tw, th) {
  const targetAspect = tw / th
  const sourceAspect = sw / sh
  if (sourceAspect > targetAspect) {
    const cropH = sh
    const cropW = sh * targetAspect
    return { left: (sw - cropW) / 2, top: 0, cropW, cropH }
  }
  const cropW = sw
  const cropH = sw / targetAspect
  return { left: 0, top: (sh - cropH) / 2, cropW, cropH }
}

function resizeImage(data, sw, sh, channels, tw, th) {
  checkDimensions(sw, sh)
  checkDimensions(tw, th)
  checkDimensions(tw, sh)
  const box = fitBox(sw, sh, tw, th)
  const horizontal = resampleHorizontal(data, sw, sh, channels, box.left, box.cropW, tw)
  return resampleVertical(horizontal, tw, sh, channels, box.top, box.cropH, th)
}

function buildMask(width, height, roundShape) {
  checkDimensions(width, height)
  const mask = new Uint8Array(width * height)
  if (roundShape) {
    const mx = Math.min(Math.round(width * ELLIPSE_INSET), Math.max(0, Math.floor((width - 1) / 2)))
    const my = Math.min(Math.round(height * ELLIPSE_INSET), Math.max(0, Math.floor((height - 1) / 2)))
    const x0 = mx
    const x1 = width - mx
    const y0 = my
    const y1 = height - my
    const cx = (x0 + x1) / 2
    const cy = (y0 + y1) / 2
    const rx = (x1 - x0 + 1) / 2
    const ry = (y1 - y0 + 1) / 2
    for (let y = 0; y < height; y += 1) {
      for (let x = 0; x < width; x += 1) {
        const dx = (x - cx) / rx
        const dy = (y - cy) / ry
        if (dx * dx + dy * dy <= 1) mask[y * width + x] = 1
      }
    }
  } else {
    const mx = Math.min(Math.round(width * RECT_INSET), Math.max(0, Math.floor((width - 1) / 2)))
    const my = Math.min(Math.round(height * RECT_INSET), Math.max(0, Math.floor((height - 1) / 2)))
    for (let y = my; y <= height - my; y += 1) {
      for (let x = mx; x <= width - mx; x += 1) {
        if (y >= 0 && y < height && x >= 0 && x < width) mask[y * width + x] = 1
      }
    }
  }
  return mask
}

class Checker {
  constructor(runDir, root) {
    this.runDir = runDir
    this.root = root
    this.items = []
    this.checked = 0
    this.skippedNodes = 0
    this.cacheSource = new Map()
    this.cacheResized = new Map()
    this.cacheMasks = new Map()
    this.decodeFailures = new Map()
    this.cacheUsage = { source: 0, resized: 0, mask: 0 }
    this.conflicts = new Set()
    this.reuseCounts = new Map()
    this.occlusionReason = () => null
  }

  item(entry, action, reason, extra = {}) {
    this.checked += 1
    const base = {
      action,
      nodeId: entry.node.id,
      box: entry.box.map(boxNumber),
      reason,
    }
    for (const [key, value] of Object.entries(extra)) {
      if (value !== undefined && value !== null) base[key] = value
    }
    this.items.push(base)
  }

  cacheBytes(kind, value) {
    if (kind === "source") return value.rgb.byteLength + (value.alpha ? value.alpha.byteLength : 0)
    return value.byteLength
  }

  evictCache(kind, map, key) {
    const value = map.get(key)
    if (value === undefined) return
    this.cacheUsage[kind] -= this.cacheBytes(kind, value)
    map.delete(key)
  }

  cacheSet(kind, key, value, maxEntries) {
    const map = kind === "source" ? this.cacheSource : kind === "resized" ? this.cacheResized : this.cacheMasks
    const quota =
      kind === "source" ? CACHE_SOURCE_BYTES : kind === "resized" ? CACHE_RESIZED_BYTES : CACHE_MASK_BYTES
    if (map.has(key)) this.evictCache(kind, map, key)
    const bytes = this.cacheBytes(kind, value)
    if (bytes > quota) return false
    while (map.size > 0 && (map.size >= maxEntries || this.cacheUsage[kind] + bytes > quota)) {
      this.evictCache(kind, map, map.keys().next().value)
    }
    map.set(key, value)
    this.cacheUsage[kind] += bytes
    return true
  }

  mae(ref, path, entry, refImage, boxPx, roundShape) {
    const [left, top, width, height] = boxPx
    const maskKey = `${width},${height},${roundShape ? 1 : 0}`
    let mask = this.cacheMasks.get(maskKey)
    if (!mask) {
      mask = buildMask(width, height, roundShape)
      this.cacheSet("mask", maskKey, mask, Number.POSITIVE_INFINITY)
    }
    const key = `${path}\0${width}\0${height}\0${roundShape ? 1 : 0}`
    let resized = this.cacheResized.get(key)
    if (!resized) {
      let source = this.cacheSource.get(path)
      if (!source) {
        const failed = this.decodeFailures.get(path)
        if (failed) throw failed
        try {
          source = decodeImage(readFileSync(path))
        } catch (error) {
          this.decodeFailures.set(path, error)
          throw error
        }
        this.cacheSet("source", path, source, 16)
      }
      if (source.alpha) {
        let alphaResized
        try {
          alphaResized = resizeImage(source.alpha, source.width, source.height, 1, width, height)
        } catch (error) {
          if (error instanceof ImageLimitExceeded) throw error
          throw new TransparentCandidate()
        }
        let minAlpha = 255
        for (let i = 0; i < mask.length; i += 1) {
          if (mask[i] && alphaResized[i] < minAlpha) minAlpha = alphaResized[i]
        }
        if (minAlpha < 255) throw new TransparentCandidate()
      }
      resized = resizeImage(source.rgb, source.width, source.height, 3, width, height)
      this.cacheSet("resized", key, resized, 64)
    }
    let total = 0
    let count = 0
    const refW = refImage.width
    const refRgb = refImage.rgb
    for (let y = 0; y < height; y += 1) {
      for (let x = 0; x < width; x += 1) {
        const mi = y * width + x
        if (!mask[mi]) continue
        const rp = ((top + y) * refW + (left + x)) * 3
        const cp = mi * 3
        total +=
          Math.abs(refRgb[rp] - resized[cp]) +
          Math.abs(refRgb[rp + 1] - resized[cp + 1]) +
          Math.abs(refRgb[rp + 2] - resized[cp + 2])
        count += 1
      }
    }
    if (!count) return 255
    return total / (count * 3)
  }
}

function loadReference(checker, manifest, rootW, rootH) {
  const shots = manifest.screenshots
  const refInfo = shots && typeof shots === "object" ? shots.reference : null
  if (!refInfo || typeof refInfo !== "object") throw new SkipRun("reference_unavailable")
  let refRel = refInfo.path
  if (typeof refRel !== "string" || !refRel) refRel = "source/figma/reference-screenshot.png"
  const refPath = safeRelPath(checker.runDir, refRel)
  if (!refPath || !isFile(refPath)) throw new SkipRun("reference_unavailable")
  if (basename(refPath).toLowerCase().startsWith("component-recognition-screenshot"))
    throw new SkipRun("reference_mismatch")
  const scale = refInfo.scale
  if (!isNumber(scale) || scale <= 0) throw new SkipRun("reference_scale_invalid")
  const expectedW = rootW * scale
  const expectedH = rootH * scale
  const imagePath = realpathSync(refPath)
  if (!isInside(imagePath, checker.runDir)) throw new SkipRun("reference_unavailable")
  let img
  try {
    img = decodeImage(readFileSync(imagePath))
  } catch {
    throw new SkipRun("reference_unavailable")
  }
  if (Math.abs(img.width - expectedW) > 1 || Math.abs(img.height - expectedH) > 1)
    throw new SkipRun("reference_mismatch")
  for (const [field, actual] of [
    ["width", img.width],
    ["height", img.height],
  ]) {
    const declared = refInfo[field]
    if (isNumber(declared) && Math.abs(declared - actual) > 1) throw new SkipRun("reference_mismatch")
  }
  return img
}

function buildCandidates(runDir, figmaDir, pageCacheDir) {
  const assetsDir = join(figmaDir, "assets")
  const candidateDirs = []
  for (const directory of [assetsDir, pageCacheDir]) {
    if (isDir(directory) && isInside(directory, runDir)) candidateDirs.push(directory)
  }
  const grouped = new Map()
  for (const directory of candidateDirs) {
    let names
    try {
      names = readdirSync(directory).sort()
    } catch {
      continue
    }
    const isAssets = realpathSync(directory).toLowerCase() === realpathSync(assetsDir).toLowerCase()
    for (const name of names) {
      const match = IMAGE_FILE_RE.exec(name)
      if (!match) continue
      const full = join(directory, name)
      if (!isInside(full, directory) || !isInside(full, runDir)) continue
      let st
      try {
        st = statSync(full)
      } catch {
        continue
      }
      if (!st.isFile() || st.size <= 0 || st.size > MAX_ASSET_BYTES) continue
      let digest
      try {
        digest = sha256File(full)
      } catch {
        continue
      }
      const rel = relative(runDir, full).replaceAll("\\", "/")
      const ref = match[1]
      if (!grouped.has(ref)) grouped.set(ref, new Map())
      const byHash = grouped.get(ref)
      if (!byHash.has(digest)) byHash.set(digest, [])
      byHash.get(digest).push([isAssets ? 0 : 1, rel, realpathSync(full), name])
    }
  }
  const result = new Map()
  const conflicts = new Set()
  for (const [ref, byHash] of grouped) {
    if (byHash.size !== 1) {
      conflicts.add(ref)
      continue
    }
    const entries = [...byHash.values()][0]
    entries.sort((a, b) => {
      for (let i = 0; i < 4; i += 1) {
        if (a[i] < b[i]) return -1
        if (a[i] > b[i]) return 1
      }
      return 0
    })
    const [priority, rel, real, name] = entries[0]
    if (priority === 0) result.set(ref, { real, source: rel })
    else result.set(ref, { real, source: name, sourceKind: "page_cache" })
  }
  return { candidates: result, conflicts }
}

function sourceFields(info) {
  const fields = { source: info.source }
  if (info.sourceKind) fields.sourceKind = info.sourceKind
  return fields
}

function decide(checker, entry, currentRef, inferred, candidates, refImage, rootW, rootH) {
  const box = entry.box
  const refs = entry.refs
  const local = refs.filter((ref) => candidates.has(ref)).map((ref) => [ref, candidates.get(ref)])
  const suspicious =
    refs.length > 1 || refs.some((ref) => (checker.reuseCounts.get(ref) || 0) > 1)
  let reason = boundsReason(entry, rootW, rootH)
  if (!reason) reason = unsupportedReason(entry)
  if (!reason) reason = checker.occlusionReason(entry)
  if (reason) {
    if (suspicious) checker.item(entry, "review", reason)
    else checker.skippedNodes += 1
    return
  }
  const missing = refs.filter((ref) => !candidates.has(ref))
  if (missing.length || refs.some((ref) => checker.conflicts.has(ref))) {
    if (suspicious) checker.item(entry, "review", "missing_candidate")
    else checker.skippedNodes += 1
    return
  }
  if (!currentRef) {
    checker.item(entry, "review", "current_unresolved")
    return
  }
  if (!candidates.has(currentRef)) {
    if (suspicious) checker.item(entry, "review", "missing_candidate")
    else checker.skippedNodes += 1
    return
  }
  const roundShape = isRoundShape(entry.node, box)
  const sx = refImage.width / rootW
  const sy = refImage.height / rootH
  const left = Math.round(box[0] * sx)
  const top = Math.round(box[1] * sy)
  const width = Math.round(box[2] * sx)
  const height = Math.round(box[3] * sy)
  if (left < 0 || top < 0 || width <= 0 || height <= 0 || left + width > refImage.width || top + height > refImage.height) {
    if (suspicious) checker.item(entry, "review", "out_of_bounds")
    else checker.skippedNodes += 1
    return
  }
  const boxPx = [left, top, width, height]
  const scores = new Map()
  const infoByRef = new Map(local)
  for (const [ref, info] of local) {
    try {
      scores.set(ref, checker.mae(ref, info.real, entry, refImage, boxPx, roundShape))
    } catch (error) {
      if (error instanceof TransparentCandidate) {
        checker.item(entry, "review", "transparent_candidate")
        return
      }
      if (error instanceof UnsupportedImage) {
        if (suspicious) checker.item(entry, "review", "unsupported_format")
        else checker.skippedNodes += 1
        return
      }
      if (error instanceof DecoderUnavailable) {
        if (suspicious) checker.item(entry, "review", "decoder_unavailable")
        else checker.skippedNodes += 1
        return
      }
      if (error instanceof DecodeTimeout) {
        if (suspicious) checker.item(entry, "review", "decode_timeout")
        else checker.skippedNodes += 1
        return
      }
      if (error instanceof ImageLimitExceeded) {
        if (suspicious) checker.item(entry, "review", "image_limit")
        else checker.skippedNodes += 1
        return
      }
      if (suspicious) checker.item(entry, "review", "candidate_unreadable")
      else checker.skippedNodes += 1
      return
    }
  }
  const ordered = [...scores.entries()].sort((a, b) => {
    if (a[1] !== b[1]) return a[1] - b[1]
    return a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : 0
  })
  if (ordered.length === 1) {
    const [ref, mae] = ordered[0]
    if (ref !== currentRef) {
      checker.item(entry, "review", "missing_candidate")
      return
    }
    if (mae <= SINGLE_MAE_REVIEW) {
      checker.checked += 1
      return
    }
    checker.item(entry, "review", "poor_match", {
      currentRef,
      bestRef: ref,
      ...sourceFields(infoByRef.get(ref)),
      mae: round2(mae),
      currentMae: round2(scores.get(currentRef)),
      inferred,
    })
    return
  }
  const [bestRef, bestMae] = ordered[0]
  const secondMae = ordered[1][1]
  const currentMae = scores.get(currentRef)
  const gap = secondMae - bestMae
  if (bestRef === currentRef) {
    if (bestMae <= RECOMMEND_MAX_MAE) {
      checker.checked += 1
      return
    }
    checker.item(entry, "review", "poor_match", {
      currentRef,
      bestRef,
      ...sourceFields(infoByRef.get(bestRef)),
      mae: round2(bestMae),
      currentMae: round2(currentMae),
      gap: round2(gap),
      inferred,
    })
    return
  }
  if (bestMae <= RECOMMEND_MAX_MAE && currentMae - bestMae >= RECOMMEND_CURRENT_GAP && gap >= RECOMMEND_SECOND_GAP) {
    checker.item(entry, "recommend", "multi_fill", {
      currentRef,
      bestRef,
      ...sourceFields(infoByRef.get(bestRef)),
      mae: round2(bestMae),
      currentMae: round2(currentMae),
      gap: round2(gap),
      inferred,
    })
    return
  }
  let why
  if (bestMae > RECOMMEND_MAX_MAE) why = "best_poor"
  else if (currentMae - bestMae < RECOMMEND_CURRENT_GAP) why = "small_gain"
  else why = "small_gap"
  checker.item(entry, "review", why, {
    currentRef,
    bestRef,
    ...sourceFields(infoByRef.get(bestRef)),
    mae: round2(bestMae),
    currentMae: round2(currentMae),
    gap: round2(gap),
    inferred,
  })
}

function stableStringify(value) {
  if (value === null || typeof value !== "object") return JSON.stringify(value)
  if (Array.isArray(value)) return `[${value.map((item) => stableStringify(item)).join(",")}]`
  const keys = Object.keys(value).sort()
  return `{${keys.map((key) => `${JSON.stringify(key)}:${stableStringify(value[key])}`).join(",")}}`
}

function emit(payload) {
  process.stdout.write(`${JSON.stringify(payload)}\n`)
  return 0
}

function skipped(reason, checked = 0, skippedNodes = 0) {
  return { status: "skipped", reason, checked, skippedNodes, items: [] }
}

function parseArgs(argv) {
  let runDir = null
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i]
    if (arg === "--run-dir") {
      if (i + 1 >= argv.length) throw new Error("--run-dir requires a value")
      runDir = argv[i + 1]
      i += 1
    } else if (arg.startsWith("--run-dir=")) {
      runDir = arg.slice("--run-dir=".length)
    } else if (arg === "--help" || arg === "-h") {
      process.stderr.write('usage: figma-asset-check.mjs --run-dir "<designToArktsRunDir>"\n')
      process.exit(0)
    } else {
      throw new Error(`unrecognized argument: ${arg}`)
    }
  }
  if (!runDir) throw new Error("--run-dir is required")
  return { runDir }
}

function main(argv) {
  let args
  try {
    args = parseArgs(argv)
  } catch (error) {
    process.stderr.write(`figma-asset-check: ${error.message}\n`)
    return 2
  }
  const runDir = resolvePath(args.runDir)
  if (!isDir(runDir)) {
    process.stderr.write("figma-asset-check: --run-dir must be an existing directory\n")
    return 2
  }

  const statePath = safeRelPath(runDir, "workflow-state.json")
  if (!statePath || !isFile(statePath)) return emit(skipped("workflow_state_unavailable"))
  let state
  try {
    state = readJson(statePath)
  } catch {
    return emit(skipped("workflow_state_unavailable"))
  }
  if (!state || typeof state !== "object" || state.designSource !== "figma" || state.variant !== "full")
    return emit(skipped("not_figma_full"))

  const manifestPath = safeRelPath(runDir, "inputs-manifest.json")
  if (!manifestPath || !isFile(manifestPath)) return emit(skipped("inputs_manifest_unavailable"))
  let manifest
  try {
    manifest = readJson(manifestPath)
  } catch {
    return emit(skipped("inputs_manifest_unavailable"))
  }
  if (!manifest || typeof manifest !== "object") return emit(skipped("inputs_manifest_unavailable"))
  if (manifest.designSource !== undefined && manifest.designSource !== null && manifest.designSource !== "figma")
    return emit(skipped("not_figma_full"))

  const visionPath = safeRelPath(runDir, "stage2/component-vision-analysis.json")
  if (visionPath && isFile(visionPath)) {
    let vision = null
    try {
      vision = readJson(visionPath)
    } catch {
      vision = null
    }
    if (vision && typeof vision === "object") {
      if (vision.status === "degraded") return emit(skipped("degraded_vision_evidence"))
      if (vision.schemaVersion === 2 && vision.status !== "ok") return emit(skipped("degraded_vision_evidence"))
    }
  }

  let nodeId = typeof manifest.nodeId === "string" ? manifest.nodeId : null
  let fileKey = manifest.figmaFileKey || manifest.fileKey
  fileKey = typeof fileKey === "string" ? fileKey : null

  const identityPath = safeRelPath(runDir, "source/figma/target-page-identity.json")
  if (identityPath && isFile(identityPath)) {
    let identity
    try {
      identity = readJson(identityPath)
    } catch {
      return emit(skipped("target_identity_unavailable"))
    }
    if (identity && typeof identity === "object") {
      const idKey = identity.fileKey
      const idNode = identity.nodeId
      if (!fileKey && typeof idKey === "string") fileKey = idKey
      if (!nodeId && typeof idNode === "string") nodeId = idNode
      if (typeof idKey === "string" && fileKey && idKey !== fileKey) return emit(skipped("target_mismatch"))
      if (typeof idNode === "string" && nodeId && idNode !== nodeId) return emit(skipped("target_mismatch"))
    }
  }

  if (!nodeId || !fileKey) return emit(skipped("missing_target"))
  if (!/^[A-Za-z0-9_-]+$/.test(fileKey)) return emit(skipped("invalid_target"))
  if (nodeId.includes("/") || nodeId.includes("\\") || nodeId.includes("..") || nodeId.includes("\0"))
    return emit(skipped("invalid_target"))
  const nodeDirName = nodeId.replaceAll(":", "_")

  const figmaDir = join(runDir, "source", "figma")
  const cacheRoot = join(figmaDir, ".figma-to-code", "cache", "assets")
  const pageCacheDir = join(cacheRoot, fileKey, nodeDirName)
  if (!isDir(pageCacheDir) || !isInside(pageCacheDir, cacheRoot) || !isInside(pageCacheDir, runDir))
    return emit(skipped("cache_missing"))
  let cacheNames
  try {
    cacheNames = readdirSync(pageCacheDir).sort()
  } catch {
    return emit(skipped("cache_missing"))
  }
  const documents = []
  for (const name of cacheNames) {
    if (!(name.startsWith("figma_node_") && name.endsWith(".json"))) continue
    const candidate = join(pageCacheDir, name)
    if (!isInside(candidate, pageCacheDir) || !isInside(candidate, runDir)) continue
    if (!isFile(candidate)) continue
    let data
    try {
      data = readJson(candidate)
    } catch {
      continue
    }
    if (!data || typeof data !== "object") continue
    const nodes = data.nodes
    if (!nodes || typeof nodes !== "object") continue
    const target = nodes[nodeId]
    if (!target || typeof target !== "object") continue
    const document = target.document
    if (document && typeof document === "object" && !Array.isArray(document)) documents.push(document)
  }
  if (!documents.length) return emit(skipped("cache_missing"))
  const canonical = new Set(documents.map((doc) => stableStringify(doc)))
  if (canonical.size > 1) return emit(skipped("cache_ambiguous"))
  const root = documents[0]

  const rootBb = bbox(root)
  if (!rootBb || rootBb[2] <= 0 || rootBb[3] <= 0) return emit(skipped("invalid_root_size"))
  const rootW = rootBb[2]
  const rootH = rootBb[3]

  const jsxPath = safeRelPath(runDir, "source/figma/page.jsx")
  if (!jsxPath || !isFile(jsxPath)) return emit(skipped("jsx_unavailable"))
  let jsxText
  try {
    jsxText = readFileSync(jsxPath, "utf8")
    if (jsxText.charCodeAt(0) === 0xfeff) jsxText = jsxText.slice(1)
  } catch {
    return emit(skipped("jsx_unavailable"))
  }
  const jsxRefs = new Set([...jsxText.matchAll(JSX_IMAGE_SOURCE)].map((match) => match[1]))

  const checker = new Checker(runDir, root)
  const { candidates, conflicts } = buildCandidates(runDir, figmaDir, pageCacheDir)
  const entries = flatten(root)
  const rootRect = [0, 0, rootW, rootH]
  const paintRecords = []
  for (const entry of entries) {
    const alpha = paintAlpha(entry)
    if (alpha <= 0.02 || !entry.box) continue
    let clipped = clipBox(entry.box, entry.clips)
    if (!clipped) continue
    clipped = clipBox(clipped, [rootRect])
    if (!clipped || clipped[2] <= 0 || clipped[3] <= 0) continue
    paintRecords.push([entry, clipped, alpha])
  }

  const scope = []
  const reuseCounts = new Map()
  for (const entry of entries) {
    if (entry.index === 0) continue
    if (entry.hidden || entry.opacity <= 1e-4) continue
    const box = entry.box
    if (!box || box[2] <= 0 || box[3] <= 0) continue
    if (overlapArea(box, rootRect) <= 0.01) continue
    const refs = visibleImageRefs(entry)
    if (!refs.length) continue
    entry.refs = refs
    scope.push(entry)
    for (const ref of refs) reuseCounts.set(ref, (reuseCounts.get(ref) || 0) + 1)
  }
  const score = (entry) =>
    entry.refs.filter((ref) => (reuseCounts.get(ref) || 0) > 1).length +
    (entry.refs.length > 1 ? 2 : 0) +
    (isRoundShape(entry.node, entry.box) ? 1 : 0)
  scope.sort((a, b) => score(b) - score(a) || a.index - b.index)
  const selected = scope.slice(0, MAX_SLOTS)
  checker.conflicts = conflicts
  checker.reuseCounts = reuseCounts
  checker.skippedNodes = scope.length - selected.length

  checker.occlusionReason = (entry) => {
    const box = entry.box
    const area = box[2] * box[3]
    if (area <= 0) return null
    const targetIndex = entry.index
    let covered = 0
    for (const [other, clipped, alpha] of paintRecords) {
      if (other.index <= targetIndex) continue
      if (other.ancestors.includes(targetIndex)) continue
      covered += overlapArea(box, clipped) * Math.min(1, alpha)
    }
    return covered / area >= OCCLUSION_RATIO ? "occluded" : null
  }

  let reference = null
  const getReference = () => {
    if (!reference) reference = loadReference(checker, manifest, rootW, rootH)
    return reference
  }

  for (const entry of selected) {
    const refs = entry.refs
    if (refs.length > MAX_REFS_PER_SLOT) {
      checker.skippedNodes += 1
      continue
    }
    const nodeMarkerId = entry.node.id
    const marker = markerRefs(jsxText, typeof nodeMarkerId === "string" ? nodeMarkerId : "")
    let currentRef
    let inferred
    if (marker.matched) {
      if (marker.unparsed || marker.refs.size !== 1) {
        checker.item(entry, "review", "current_unresolved")
        continue
      }
      const candidateRef = [...marker.refs][0]
      if (!refs.includes(candidateRef)) {
        checker.item(entry, "review", "current_unresolved")
        continue
      }
      currentRef = candidateRef
      inferred = false
    } else {
      const intersection = refs.filter((ref) => jsxRefs.has(ref))
      if (intersection.length === 1) {
        currentRef = intersection[0]
        inferred = true
      } else {
        checker.item(entry, "review", "current_unresolved")
        continue
      }
    }
    let refImage
    try {
      refImage = getReference()
    } catch (error) {
      if (error instanceof SkipRun) return emit(skipped(error.reason))
      throw error
    }
    decide(checker, entry, currentRef, inferred, candidates, refImage, rootW, rootH)
  }

  checker.items.sort((a, b) => {
    const pa = a.action === "recommend" ? 0 : 1
    const pb = b.action === "recommend" ? 0 : 1
    if (pa !== pb) return pa - pb
    const na = String(a.nodeId)
    const nb = String(b.nodeId)
    if (na !== nb) return na < nb ? -1 : 1
    const sa = stableStringify(a)
    const sb = stableStringify(b)
    return sa < sb ? -1 : sa > sb ? 1 : 0
  })
  return emit({
    status: "ok",
    checked: checker.checked,
    skippedNodes: checker.skippedNodes,
    items: checker.items,
  })
}

function resolvePath(value) {
  return isAbsolute(value) ? value : join(process.cwd(), value)
}

try {
  process.exitCode = main(process.argv.slice(2))
} catch (error) {
  process.stderr.write(`figma-asset-check: internal error (${error && error.name ? error.name : "Error"})\n`)
  process.exitCode = 1
}
