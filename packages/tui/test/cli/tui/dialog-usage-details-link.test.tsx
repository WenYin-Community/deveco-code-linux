import { expect, spyOn, test } from "bun:test"
import { mountUsagePanel } from "../../fixture/usage-panel"
import * as links from "../../../src/deveco-links"
import * as openModule from "open"

const todayMs = Date.UTC(new Date().getUTCFullYear(), new Date().getUTCMonth(), new Date().getUTCDate())
const dayIso = (offset: number) => new Date(todayMs - offset * 86_400_000).toISOString().slice(0, 10)
const tokens = { input: 1_000, output: 100, reasoning: 0, cache: { read: 0, write: 0 } }
const statsFixture = {
  directory: undefined,
  total: { sessions: 1, messages: 1, cost: 0, longestDuration: 0, tokens },
  models: [{ providerID: "deveco", modelID: "GLM-5.1", messages: 1, cost: 0, tokens, daily: [] }],
  session: {
    sessionID: "ses_link_fixture",
    title: "Link fixture session",
    model: { providerID: "deveco", modelID: "GLM-5.1" },
    messages: 1,
    cost: 0,
    durationApi: 0,
    durationWall: 0,
    additions: 0,
    deletions: 0,
    tokens,
  },
  daily: [{ date: dayIso(0), messages: 1, tokens: 1_000 }],
}

test("clicking the benefits link opens the credit details URL", async () => {
  const opened: string[] = []
  // The component imports `open` as a default binding, so the spy has to be
  // installed on the module namespace before the first render.
  const original = openModule.default
  spyOn(openModule, "default").mockImplementation(((url: string) => {
    opened.push(url)
    return Promise.resolve(original as never)
  }) as never)

  const panel = await mountUsagePanel({
    initialTab: "usage",
    statsFixture,
    quotaFixture: { credits: { status: "ok", balance: 1680, used: 320, total: 2000 } },
  })
  try {
    const frame = await panel.frameWith("View benefits")
    const lines = frame.split("\n")
    const y = lines.findIndex((line) => line.includes("View benefits"))
    const x = Bun.stringWidth(lines[y].slice(0, lines[y].indexOf("View benefits"))) + 1
    await panel.setup.mockMouse.click(x, y)
    await Bun.sleep(20)
    expect(opened).toEqual([links.DEVECO_CREDIT_DETAILS_URL])
  } finally {
    panel.cleanup()
  }
})
