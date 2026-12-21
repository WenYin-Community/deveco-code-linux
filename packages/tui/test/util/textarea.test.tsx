/** @jsxImportSource @opentui/solid */
import { TextareaRenderable } from "@opentui/core"
import { testRender } from "@opentui/solid"
import { expect, test } from "bun:test"
import { attachTextareaSelectionSnap } from "../../src/util/textarea"

test("attachTextareaSelectionSnap snaps CJK selection cursor", async () => {
  let input!: TextareaRenderable
  const app = await testRender(
    () => (
      <box width={20} height={5}>
        <textarea
          ref={(r: TextareaRenderable) => {
            input = attachTextareaSelectionSnap(r)
          }}
          focused
          width={20}
          height={5}
        />
      </box>
    ),
    { width: 20, height: 5 },
  )
  try {
    await app.renderOnce()
    input.setText("中文ab")
    input.cursorOffset = 0
    await app.renderOnce()
    app.renderer.startSelection(input as never, 0, 0)
    app.renderer.updateSelection(input as never, 1, 0, { finishDragging: false })
    await app.renderOnce()
    expect(input.cursorOffset).toBe(2)
    app.renderer.updateSelection(input as never, 3, 0, { finishDragging: true })
    await app.renderOnce()
    expect(input.cursorOffset).toBe(4)
    expect(input.getSelectedText()).toBe("中文")
  } finally {
    app.renderer.destroy()
  }
})

test("attachTextareaSelectionSnap snaps cursor on CJK click", async () => {
  let input!: TextareaRenderable
  const app = await testRender(
    () => (
      <box width={20} height={5}>
        <textarea
          ref={(r: TextareaRenderable) => {
            input = attachTextareaSelectionSnap(r)
          }}
          focused
          width={20}
          height={5}
        />
      </box>
    ),
    { width: 20, height: 5 },
  )
  try {
    await app.renderOnce()
    input.setText("中文ab")
    input.cursorOffset = 0
    await app.renderOnce()
    await app.mockMouse.click(1, 0)
    await app.renderOnce()
    expect(input.cursorOffset).toBe(2)
    await app.mockMouse.click(3, 0)
    await app.renderOnce()
    expect(input.cursorOffset).toBe(4)
    await app.mockMouse.click(5, 0)
    await app.renderOnce()
    expect(input.cursorOffset).toBe(5)
  } finally {
    app.renderer.destroy()
  }
})

test("attachTextareaSelectionSnap snaps multiline selection cursor", async () => {
  let input!: TextareaRenderable
  const app = await testRender(
    () => (
      <box width={20} height={5}>
        <textarea
          ref={(r: TextareaRenderable) => {
            input = attachTextareaSelectionSnap(r)
          }}
          focused
          width={20}
          height={5}
        />
      </box>
    ),
    { width: 20, height: 5 },
  )
  try {
    await app.renderOnce()
    input.setText("ab\n中文cd")
    input.cursorOffset = 0
    await app.renderOnce()
    app.renderer.startSelection(input as never, 0, 0)
    app.renderer.updateSelection(input as never, 1, 1, { finishDragging: false })
    await app.renderOnce()
    expect(input.visualCursor.logicalRow).toBe(1)
    expect(input.cursorOffset).toBe(5)
  } finally {
    app.renderer.destroy()
  }
})
