/** @jsxImportSource @opentui/solid */
import { afterEach, expect, test } from "bun:test"
import { testRender } from "@opentui/solid"
import type { BoxRenderable, TextRenderable } from "@opentui/core"
import { sessionScrollboxOptions } from "../../../src/routes/session"
import { SplitBorder } from "../../../src/ui/border"

let setup: Awaited<ReturnType<typeof testRender>> | undefined
afterEach(() => {
  setup?.renderer.destroy()
  setup = undefined
})

const USER_TEXT =
  "预期结果是否符合: grep (N matches): + 前 20 匹配行; 逻辑匹配 (path:N:) 计数, 行数准确, 不把控制台折行算成新匹配"
const TOOL_TEXT =
  "$ foreach ($p in @('out_my8bwa5n_1jjp7x','out_my8bwajo_p9jtwj')) { $j = Get-Content \"D:\\git_project\\ss-regress\\.deveco\\tool-output\\$p\\_meta\\index.json\" -Raw | ConvertFrom-Json; $third = $j.PSObject.Properties | Where-Object { $_.Name -notin @('command','sections') }; \"$p : propName=$($third.Name) innerTokenKeys=$($third.Value.PSObject.Properties.Name.Count)\" }"

let refs: {
  user?: { box: BoxRenderable; text: TextRenderable }
  tool?: { box: BoxRenderable; text: TextRenderable }
} = {}

function Transcript() {
  refs = {}
  const options = sessionScrollboxOptions(true)
  return (
    <box flexDirection="row" flexGrow={1} width="100%" height="100%">
      <box flexGrow={1} minHeight={0} paddingBottom={1} paddingLeft={2} paddingRight={2} gap={1}>
        <scrollbox
          viewportOptions={options.viewportOptions}
          verticalScrollbarOptions={{
            ...options.verticalScrollbarOptions,
            trackOptions: { backgroundColor: "#222222", foregroundColor: "#888888" },
          }}
          stickyScroll={true}
          stickyStart="bottom"
          flexGrow={1}
        >
          <box border={["left"]} borderColor="#38bdf8" customBorderChars={SplitBorder.customBorderChars}>
            <box
              ref={(el: BoxRenderable) => (refs.user = { ...refs.user!, box: el })}
              paddingTop={1}
              paddingBottom={1}
              paddingLeft={2}
              backgroundColor="#141414"
              flexShrink={0}
            >
              <text ref={(el: TextRenderable) => (refs.user = { ...refs.user!, text: el })} fg="#f8fafc">
                {USER_TEXT}
              </text>
            </box>
          </box>
          <box
            border={["left"]}
            borderColor="#333333"
            customBorderChars={SplitBorder.customBorderChars}
            paddingTop={1}
            paddingBottom={1}
            paddingLeft={2}
            marginTop={1}
            gap={1}
            backgroundColor="#141414"
          >
            <text paddingLeft={3} fg="#64748b">
              # memory-write
            </text>
            <box ref={(el: BoxRenderable) => (refs.tool = { ...refs.tool!, box: el })} gap={1}>
              <text ref={(el: TextRenderable) => (refs.tool = { ...refs.tool!, text: el })} fg="#f8fafc">
                {TOOL_TEXT}
              </text>
            </box>
          </box>
        </scrollbox>
      </box>
    </box>
  )
}

// The scrollbox must not let text render wider than the padded box that holds
// it; otherwise long wrapped lines spill past the box background on narrow
// terminals.
test("transcript text stays inside its boxes at narrow widths", async () => {
  for (const width of [120, 100, 90, 80]) {
    setup = await testRender(() => <Transcript />, { width, height: 16 })
    await setup.renderOnce()
    await setup.renderOnce()

    const user = refs.user!
    const tool = refs.tool!
    expect(user.text.x + user.text.width).toBeLessThanOrEqual(user.box.x + user.box.width)
    expect(tool.text.x + tool.text.width).toBeLessThanOrEqual(tool.box.x + tool.box.width)

    const frame = setup.captureCharFrame()
    expect(frame).toContain("不把控制台折行算成新匹配")
    expect(frame).toContain("memory-write")
    expect(frame).toContain("innerTokenKeys=")

    setup.renderer.destroy()
    setup = undefined
  }
})
