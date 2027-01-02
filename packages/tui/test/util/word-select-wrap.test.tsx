/** @jsxImportSource @opentui/solid */
import { MouseButton, TextareaRenderable, TextRenderable, type MouseEvent } from "@opentui/core"
import { testRender } from "@opentui/solid"
import { expect, test } from "bun:test"
import { selectWordAt } from "../../src/util/word-select"

type RenderedApp = Awaited<ReturnType<typeof testRender>>

async function withTextarea(
  width: number,
  height: number,
  text: string,
  fn: (ctx: { input: TextareaRenderable; app: RenderedApp }) => Promise<void>,
) {
  let input!: TextareaRenderable
  let app!: RenderedApp
  app = await testRender(
    () => (
      <box width={width} height={height} flexDirection="column">
        <box
          onMouseDown={(evt: MouseEvent) => {
            if (evt.button === MouseButton.LEFT) selectWordAt(app.renderer, evt.target, evt.x, evt.y)
          }}
        >
          <textarea
            ref={(r: TextareaRenderable) => {
              input = r
            }}
            focused
            width={width}
            height={height}
          />
        </box>
      </box>
    ),
    { width, height },
  )
  try {
    await app.renderOnce()
    input.setText(text)
    await app.renderOnce()
    await fn({ input, app })
  } finally {
    app.renderer.destroy()
  }
}

test("double click on a soft-wrapped visual row selects the word under the cursor", async () => {
  await withTextarea(20, 5, "alpha beta gamma delta epsilon zeta", async ({ input, app }) => {
    // Row 0: "alpha beta gamma ", row 1: "delta epsilon zeta"
    await app.mockMouse.doubleClick(8, 1)
    await app.renderOnce()
    expect(input.getSelectedText()).toBe("epsilon")
  })
})

test("double click selects a word broken across soft-wrapped rows", async () => {
  await withTextarea(5, 5, "abcdefghijklmno", async ({ input, app }) => {
    await app.mockMouse.doubleClick(1, 1)
    await app.renderOnce()
    expect(input.getSelectedText()).toBe("abcdefghijklmno")
  })
})

test("double click works on a logical line that follows a wrapped line", async () => {
  await withTextarea(12, 6, "alpha beta gamma\ndelta epsilon", async ({ input, app }) => {
    // Row 0: "alpha beta ", row 1: "gamma", row 2: "delta epsilon"
    await app.mockMouse.doubleClick(8, 2)
    await app.renderOnce()
    expect(input.getSelectedText()).toBe("epsilon")
  })
})

test("double click works on soft-wrapped CJK text", async () => {
  await withTextarea(6, 4, "你好世界你好世界", async ({ input, app }) => {
    await app.mockMouse.doubleClick(1, 1)
    await app.renderOnce()
    expect(input.getSelectedText()).toBe("你好世界你好世界")
  })
})

test("double click on a scrolled textarea maps viewport rows correctly", async () => {
  await withTextarea(
    20,
    3,
    "aaaa bbbb cccc dddd eeee ffff gggg hhhh iiii jjjj kkkk llll mmmm nnnn oooo",
    async ({ input, app }) => {
      input.cursorOffset = input.plainText.length
      await app.renderOnce()
      expect(input.scrollY).toBeGreaterThan(0)
      // Visible row 1 starts with "iiii" while scrolled
      await app.mockMouse.doubleClick(1, 1)
      await app.renderOnce()
      expect(input.getSelectedText()).toBe("iiii")
    },
  )
})

test("double click selects a wrapped word on a plain text renderable", async () => {
  let text!: TextRenderable
  const app = await testRender(
    () => (
      <box
        width={12}
        height={4}
        onMouseDown={(evt: MouseEvent) => {
          if (evt.button === MouseButton.LEFT) selectWordAt(app.renderer, evt.target, evt.x, evt.y)
        }}
      >
        <text
          ref={(r: TextRenderable) => {
            text = r
          }}
          width={12}
          wrapMode="word"
        >
          {"alpha beta gamma delta epsilon"}
        </text>
      </box>
    ),
    { width: 12, height: 4 },
  )
  try {
    await app.renderOnce()
    expect(text.virtualLineCount).toBeGreaterThan(1)
    await app.mockMouse.doubleClick(7, 1)
    await app.renderOnce()
    expect(app.renderer.getSelection()?.getSelectedText()).toBe("delta")
  } finally {
    app.renderer.destroy()
  }
})
