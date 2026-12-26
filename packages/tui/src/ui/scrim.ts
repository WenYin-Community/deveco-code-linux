import type { OptimizedBuffer, Renderable } from "@opentui/core"

// The native box fill with a translucent background blanks wide glyphs (CJK,
// emoji) under the overlay: it resets each wide-character cell to a space
// instead of keeping the glyph. Dim the cells in place instead — only the
// colors change, so every character behind the overlay stays intact.
export function dimScrim(alpha: number) {
  const factor = (255 - Math.max(0, Math.min(255, alpha))) / 255
  return function (this: Renderable, buffer: OptimizedBuffer) {
    const { fg, bg } = buffer.buffers
    const width = buffer.width
    const height = buffer.height
    const left = Math.max(0, Math.floor(this.screenX))
    const top = Math.max(0, Math.floor(this.screenY))
    const right = Math.min(width, Math.floor(this.screenX + this.width))
    const bottom = Math.min(height, Math.floor(this.screenY + this.height))
    for (let y = top; y < bottom; y++) {
      for (let x = left; x < right; x++) {
        const i = (y * width + x) * 4
        fg[i] = Math.round(fg[i] * factor)
        fg[i + 1] = Math.round(fg[i + 1] * factor)
        fg[i + 2] = Math.round(fg[i + 2] * factor)
        fg[i + 3] = 255
        bg[i] = Math.round(bg[i] * factor)
        bg[i + 1] = Math.round(bg[i + 1] * factor)
        bg[i + 2] = Math.round(bg[i + 2] * factor)
        bg[i + 3] = 255
      }
    }
  }
}
