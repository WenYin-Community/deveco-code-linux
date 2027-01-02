import { expect, test } from "bun:test"
import { MarkdownRenderable, SyntaxStyle } from "@opentui/core"
import { createTestRenderer } from "@opentui/core/testing"
import { markdownTableOptions } from "../src/util/markdown"

const TABLE = `| 预期 | 实测 |
| --- | --- |
| 1. cwd 与所有根可写 | ok |
| 2. 根外写入失败 | fail |
| 3. 相对路径按明文配置目录解析 | x |
`

test("narrow CJK table cells wrap without repeating characters", async () => {
  const { renderer, renderOnce, captureCharFrame } = await createTestRenderer({
    width: 14,
    height: 24,
    kittyKeyboard: false,
  })
  try {
    const markdown = new MarkdownRenderable(renderer, {
      id: "md",
      content: TABLE,
      syntaxStyle: SyntaxStyle.fromStyles({ default: { fg: "#ffffff" } }),
      streaming: true,
      internalBlockMode: "top-level",
      tableOptions: markdownTableOptions,
    })
    renderer.root.add(markdown)
    await renderOnce()

    const frame = captureCharFrame()
    expect(frame).toContain("│1. cwd 与│ok│")
    expect(frame).toContain("│所有根可 │  │")
    expect(frame).toContain("│写       │  │")
    expect(frame).toContain("│3. 相对路│x │")
    expect(frame).toContain("│径按明文 │  │")
    expect(frame).toContain("│配置目录 │  │")
    expect(frame).toContain("│解析     │  │")
    expect(frame).not.toContain("│按按")
    expect(frame).not.toContain("│可写")
  } finally {
    renderer.destroy()
  }
})
