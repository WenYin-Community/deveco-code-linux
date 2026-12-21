import { describe, expect, test } from "bun:test"
import { copy, copyOnSelectRelease } from "../../src/util/selection"
import type { ClipboardService } from "../../src/context/clipboard"

function setup(text = "中文") {
  let cleared = 0
  const clipboard = {
    write: async (value: string) => {
      copied = value
    },
  } as unknown as ClipboardService
  let copied = ""
  const toast = {
    show: () => {},
    error: () => {},
  }
  const selection = {
    getSelectedText: () => text,
    selectedRenderables: [] as never[],
  }
  const renderer = {
    getSelection: () => (text ? selection : null),
    clearSelection: () => {
      cleared += 1
    },
  }
  return {
    renderer,
    toast,
    clipboard,
    get cleared() {
      return cleared
    },
    get copied() {
      return copied
    },
  }
}

describe("selection copy", () => {
  test("copy keeps the selection and writes clipboard text", async () => {
    const state = setup("中文")
    expect(copy(state.renderer, state.toast, state.clipboard)).toBe(true)
    await Promise.resolve()
    expect(state.cleared).toBe(0)
    expect(state.copied).toBe("中文")
  })

  test("copyOnSelectRelease only copies when a drag ended", async () => {
    const state = setup("hello")
    expect(copyOnSelectRelease({ isDragging: false }, state.renderer, state.toast, state.clipboard)).toBe(false)
    expect(state.copied).toBe("")
    expect(copyOnSelectRelease({ isDragging: true }, state.renderer, state.toast, state.clipboard)).toBe(true)
    await Promise.resolve()
    expect(state.copied).toBe("hello")
    expect(state.cleared).toBe(0)
  })
})
