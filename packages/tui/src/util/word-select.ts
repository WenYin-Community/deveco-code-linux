import { stringWidth } from "./string-width"

// iTerm2 default "characters considered part of a word": /-+\~_.
const WORD_CHAR = /[\p{L}\p{N}_/.\-+~\\]/u

const ZERO_WIDTH_RE = /[\u200b-\u200f\u2028-\u202f\u2060-\u206f\ufe00-\ufe0f]/g

export function charClass(c: string): 0 | 1 | 2 {
  if (c === " " || c === "") return 0
  if (WORD_CHAR.test(c)) return 1
  return 2
}

export function wordBounds(
  text: string,
  charIndex: number,
): { start: number; end: number } | null {
  if (charIndex < 0 || charIndex >= text.length) return null
  if (charIndex > 0 && text.charCodeAt(charIndex) >= 0xdc00 && text.charCodeAt(charIndex) <= 0xdfff) {
    charIndex--
  }
  const cls = charClass(text[charIndex]!)

  let start = charIndex
  while (start > 0) {
    const prev = text[start - 1]!
    if (prev === "\n") break
    if (prev.charCodeAt(0) >= 0xd800 && prev.charCodeAt(0) <= 0xdbff) break
    if (charClass(prev) !== cls) break
    start--
  }

  let end = charIndex
  while (end < text.length - 1) {
    const next = text[end + 1]!
    if (next === "\n") break
    if (charClass(next) !== cls) break
    end++
    if (end < text.length - 1 && text.charCodeAt(end) >= 0xdc00 && text.charCodeAt(end) <= 0xdfff) end++
  }

  return { start, end }
}

// OpenTUI's LineInfo: one entry per soft-wrapped visual line of the whole
// renderable. `lineStartCols` is the display column in the full text where the
// visual line starts (newlines count as one column, tabs as two).
type LineInfo = {
  lineStartCols?: number[]
  lineWidthCols?: number[]
}

type SelectableRenderable = {
  plainText?: string
  content?: string
  scrollY?: number
  x?: number
  y?: number
  lineInfo?: LineInfo
}

type SelectionAPI = {
  startSelection(renderable: unknown, x: number, y: number): void
  updateSelection(renderable: unknown, x: number, y: number): void
  clearSelection(): void
}

function getTextAndSource(target: unknown): { text: string; source: SelectableRenderable } | null {
  if (!target || typeof target !== "object") return null
  const r = target as SelectableRenderable

  if (typeof r.plainText === "string") return { text: r.plainText, source: r }
  if (typeof r.content === "string") return { text: r.content, source: r }

  const parent = (target as { parent?: unknown }).parent
  if (parent) return getTextAndSource(parent)

  return null
}

// Display columns follow OpenTUI's lineInfo: newlines count as one column and tabs as two.
function displayWidthOf(ch: string): number {
  if (ch === "\n") return 1
  if (ch === "\t") return 2
  return stringWidth(ch)
}

function lineDisplayWidth(line: string): number {
  let width = 0
  for (const ch of line) width += displayWidthOf(ch)
  return width
}

// Display column of every UTF-16 index; a low surrogate shares its code point's column.
function buildColumnOffsets(text: string): number[] {
  const offsets: number[] = new Array(text.length + 1)
  let col = 0
  for (let i = 0; i < text.length; ) {
    const cp = text.codePointAt(i)!
    const size = cp > 0xffff ? 2 : 1
    offsets[i] = col
    if (size === 2) offsets[i + 1] = col
    col += displayWidthOf(text.slice(i, i + size))
    i += size
  }
  offsets[text.length] = col
  return offsets
}

function charIndexAtColumn(text: string, offsets: number[], col: number): number {
  for (let i = 0; i < text.length; ) {
    const cp = text.codePointAt(i)!
    const next = i + (cp > 0xffff ? 2 : 1)
    if (col < offsets[next]!) return i
    i = next
  }
  return text.length
}

type LineLayout = {
  starts: number[]
  widths: number[]
}

// Textareas and text renderables expose their real soft-wrapped visual lines via
// lineInfo. Anything else falls back to one visual line per "\n".
function resolveLineLayout(source: SelectableRenderable, text: string): LineLayout {
  const starts = source.lineInfo?.lineStartCols
  const widths = source.lineInfo?.lineWidthCols
  if (starts?.length && widths && widths.length === starts.length) return { starts, widths }

  const fallbackStarts: number[] = []
  const fallbackWidths: number[] = []
  let col = 0
  for (const line of text.split("\n")) {
    fallbackStarts.push(col)
    const width = lineDisplayWidth(line)
    fallbackWidths.push(width)
    col += width + 1
  }
  return { starts: fallbackStarts, widths: fallbackWidths }
}

// A column strictly inside a visual line resolves to that line. A column at the
// end of a visual line (newline cell or end of text) owns the last cell before
// it, unless the next visual line starts at that same column (soft wrap).
function positionAtColumn(layout: LineLayout, col: number): { row: number; col: number } | null {
  for (let row = 0; row < layout.starts.length; row++) {
    const start = layout.starts[row]!
    const width = layout.widths[row]!
    if (col >= start && col < start + width) return { row, col: col - start }
  }
  for (let row = 0; row < layout.starts.length; row++) {
    const start = layout.starts[row]!
    const width = layout.widths[row]!
    if (col === start + width) return { row, col: width }
  }
  return null
}

export function selectWordAt(
  renderer: SelectionAPI,
  target: unknown,
  x: number,
  y: number,
): boolean {
  const result = getTextAndSource(target)
  if (!result || result.text.length === 0) return false

  const rawText = result.text
  const text = ZERO_WIDTH_RE.test(rawText) ? rawText.replace(ZERO_WIDTH_RE, "") : rawText
  if (text.length === 0) return false

  const scrollY = result.source.scrollY ?? 0
  const renderableX = result.source.x ?? 0
  const renderableY = result.source.y ?? 0

  const localX = x - renderableX
  const localY = y - renderableY
  const visualRow = localY + scrollY

  const layout = resolveLineLayout(result.source, text)
  if (visualRow < 0 || visualRow >= layout.starts.length) return false

  const lineStart = layout.starts[visualRow]!
  const lineWidth = layout.widths[visualRow]!
  const columnOffsets = buildColumnOffsets(text)
  const clickCol = lineStart + Math.max(0, Math.min(localX, lineWidth))

  const charIndex = Math.min(charIndexAtColumn(text, columnOffsets, clickCol), text.length - 1)
  const bounds = wordBounds(text, charIndex)
  if (!bounds) return false

  const startPos = positionAtColumn(layout, columnOffsets[bounds.start]!)
  const endPos = positionAtColumn(layout, columnOffsets[Math.min(bounds.end + 1, text.length)]!)
  if (!startPos || !endPos) return false

  const startRow = startPos.row - scrollY
  const endRow = endPos.row - scrollY
  if (startRow < 0 && endRow < 0) return false

  const clampedStartRow = Math.max(startRow, 0)
  const clampedStartCol = startRow < 0 ? 0 : startPos.col

  renderer.startSelection(result.source, clampedStartCol + renderableX, clampedStartRow + renderableY)
  renderer.updateSelection(result.source, endPos.col + renderableX, endRow + renderableY)

  return true
}
