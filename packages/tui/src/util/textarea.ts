import type { TextareaRenderable } from "@opentui/core"
import { snapPromptOffset } from "../prompt/display"

export function snapTextareaCursor(input: TextareaRenderable) {
  const cursor = input.visualCursor
  const line = input.plainText.split("\n")[cursor.logicalRow]
  if (line === undefined) return
  const snapped = snapPromptOffset(line, cursor.logicalCol)
  if (snapped === cursor.logicalCol) return
  input.cursorOffset = input.cursorOffset - cursor.logicalCol + snapped
}

export function snapTextareaSelectionCursor(input: TextareaRenderable) {
  if (!input.hasSelection()) return
  snapTextareaCursor(input)
}

export function attachTextareaSelectionSnap(input: TextareaRenderable) {
  const original = input.onSelectionChanged.bind(input)
  input.onSelectionChanged = (selection) => {
    const changed = original(selection)
    snapTextareaCursor(input)
    return changed
  }
  return input
}
