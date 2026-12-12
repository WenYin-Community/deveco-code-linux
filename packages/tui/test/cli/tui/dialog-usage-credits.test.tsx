import { expect, test } from "bun:test"
import { mountUsagePanel } from "../../fixture/usage-panel"

const todayMs = Date.UTC(new Date().getUTCFullYear(), new Date().getUTCMonth(), new Date().getUTCDate())
const dayIso = (offset: number) => new Date(todayMs - offset * 86_400_000).toISOString().slice(0, 10)
const tokens = { input: 192_900, output: 3_300, reasoning: 0, cache: { read: 92_900, write: 0 } }
const statsFixture = {
  directory: undefined,
  total: { sessions: 1, messages: 1, cost: 0, longestDuration: 0, tokens },
  models: [{ providerID: "deveco", modelID: "GLM-5.1", messages: 1, cost: 0, tokens, daily: [] }],
  session: {
    sessionID: "ses_credit_fixture",
    title: "Credit fixture session",
    model: { providerID: "deveco", modelID: "GLM-5.1" },
    messages: 1,
    cost: 0,
    durationApi: 0,
    durationWall: 0,
    additions: 0,
    deletions: 0,
    tokens,
  },
  daily: [{ date: dayIso(0), messages: 1, tokens: 100_000 }],
}
// The retired token windows may still be present in a stale response; they
// must never leak into the quota area.
const hourly = { enabled: true, nextResetTime: "2026-11-13 10:00:00", total: 10, used: 4 }

test("credit balance replaces the quota bar", async () => {
  const panel = await mountUsagePanel({
    initialTab: "usage",
    statsFixture,
    quotaFixture: { hourly, credits: { status: "ok", balance: 1680, used: 320, total: 2000 } },
  })
  try {
    const frame = await panel.frameWith("Credits:")
    expect(frame).toContain("Credits:")
    expect(frame).toContain("1680")
    expect(frame).not.toContain("84.0% left")
    expect(frame).not.toContain("Quota Reset Time")
    expect(frame).not.toContain("4 / 10")
  } finally {
    panel.cleanup()
  }
})

test("missing credit usage still shows the balance and never falls back to the retired token windows", async () => {
  const panel = await mountUsagePanel({
    initialTab: "usage",
    statsFixture,
    quotaFixture: {
      hourly,
      monthly: { enabled: true, total: 100, used: 50 },
      credits: { status: "ok", balance: 1680 },
    },
  })
  try {
    const frame = await panel.frameWith("Credits:")
    expect(frame).toContain("Credits:")
    expect(frame).toContain("1680")
    expect(frame).not.toContain("% left")
    expect(frame).not.toContain("4 / 10")
    expect(frame).not.toContain("Monthly Quota")
  } finally {
    panel.cleanup()
  }
})

test("unavailable / unauthenticated render no quota row, no made-up numbers and no stale token windows", async () => {
  for (const [status, loginPrompts] of [
    ["unavailable", 0],
    ["unauthenticated", 1],
  ] as const) {
    const panel = await mountUsagePanel({
      initialTab: "usage",
      statsFixture,
      // Stale token windows may still be in the response; they must never leak.
      quotaFixture: { hourly, monthly: { enabled: true, total: 100, used: 50 }, credits: { status } },
    })
    try {
      const frame = await panel.frameWith("Current User")
      expect(frame).not.toContain("Quota Reset Time")
      expect(frame).not.toContain("Monthly Quota")
      expect(frame).not.toMatch(/[( ]4 \/ 10\)/)
      expect(frame).not.toMatch(/[( ]0 \/ 10\)/)
      expect(frame).not.toContain("% left")
      expect(frame).not.toContain("Credits:")
      // "Credit usage" and "View benefits" stay even without a balance.
      expect(frame).toContain("Credit usage")
      expect(frame).toContain("View benefits")
      expect(frame.match(/Log in to view your quota/g)?.length ?? 0).toBe(loginPrompts)
      // Only blank separator rows between the link row and the session block:
      // no empty line where a message or a bar would be.
      const lines = frame.split("\n")
      const usageIdx = lines.findIndex((line) => line.includes("Credit usage"))
      const sessionIdx = lines.findIndex((line) => line.includes("Current Session"))
      expect(lines.slice(usageIdx + 1, sessionIdx).every((line) => line.trim() === "")).toBe(true)
    } finally {
      panel.cleanup()
    }
  }
})

test("409 CreditDisabled and not_deployed (credit route missing) both render the pre-credit token page with no credit surface", async () => {
  for (const status of ["disabled", "not_deployed"] as const) {
    const panel = await mountUsagePanel({
      initialTab: "usage",
      statsFixture,
      quotaFixture: {
        hourly: { enabled: true, nextResetTime: "2026-11-30 10:00:00", total: 10, used: 4 },
        monthly: { enabled: true, nextResetTime: "2026-12-01 00:00:00", total: 100, used: 50 },
        weekly: { enabled: true, total: 999, used: 1 },
        credits: { status },
      },
    })
    try {
      const frame = await panel.frameWith("Monthly Quota:")
      expect(frame).toContain("Quota Reset Time:")
      expect(frame).toContain("60.0% left (4 / 10)")
      expect(frame).toContain("Weekly Quota:")
      expect(frame).toContain("99.9% left (1 / 999)")
      expect(frame).toContain("Monthly Quota:")
      expect(frame).toContain("50.0% left (50 / 100)")
      // The whole credit surface is hidden: no bar, no label, no details link,
      // and the token page's own login signal stays off while windows are present.
      expect(frame).not.toContain("Credits:")
      expect(frame).not.toContain("Credit usage")
      expect(frame).not.toContain("View benefits")
      expect(frame).not.toContain("Log in to view your quota")
    } finally {
      panel.cleanup()
    }
  }
})

test("409 CreditDisabled without legacy windows shows the token page's own login prompt and no credit surface", async () => {
  const panel = await mountUsagePanel({
    initialTab: "usage",
    statsFixture,
    quotaFixture: { credits: { status: "disabled" } },
  })
  try {
    const frame = await panel.frameWith("Current User")
    expect(frame).not.toContain("Quota Reset Time")
    expect(frame).not.toContain("Weekly Quota")
    expect(frame).not.toContain("Monthly Quota")
    expect(frame).not.toContain("Credits:")
    expect(frame).not.toContain("Credit usage")
    expect(frame).not.toContain("View benefits")
    // Pre-credit behaviour: an empty token quota body is the signed-out signal.
    expect(frame.match(/Log in to view your quota/g)?.length ?? 0).toBe(1)
  } finally {
    panel.cleanup()
  }
})

test("an exhausted credit balance renders as 0.00 instead of the cloud error message", async () => {
  const panel = await mountUsagePanel({
    initialTab: "usage",
    statsFixture,
    quotaFixture: { credits: { status: "ok", balance: 0, precision: 2 } },
  })
  try {
    const frame = await panel.frameWith("Credits:")
    expect(frame).toContain("Credits:")
    expect(frame).toContain("0.00")
    expect(frame).toContain("Credit usage")
    expect(frame).toContain("View benefits")
    expect(frame).not.toContain("Log in to view your quota")
  } finally {
    panel.cleanup()
  }
})

test("503 cloud messages are still shown verbatim so the user knows what to do", async () => {
  const message = "AI积分权益服务暂不可用，请稍后重试"
  const panel = await mountUsagePanel({
    initialTab: "usage",
    statsFixture,
    quotaFixture: { credits: { status: "unavailable", message } },
  })
  try {
    const frame = await panel.frameWith(message)
    expect(frame).toContain(message)
    expect(frame).toContain("Credit usage")
    expect(frame).toContain("View benefits")
    // No balance row and no login prompt while the cloud explains the failure.
    expect(frame).not.toContain("Credits:")
    expect(frame).not.toContain("Log in to view your quota")
  } finally {
    panel.cleanup()
  }
})

test("transport failure on a quota refresh keeps the last credit balance", async () => {
  let quotaCalls = 0
  const panel = await mountUsagePanel({
    initialTab: "usage",
    statsFixture,
    quotaFixture: () => {
      quotaCalls++
      if (quotaCalls === 1) return { hourly, credits: { status: "ok", balance: 1680, used: 320, total: 2000 } }
      throw new Error("transport disconnected")
    },
  })
  try {
    await panel.frameWith("Credits:")
    panel.setup.mockInput.pressKey("ARROW_RIGHT")
    panel.setup.mockInput.pressKey("ARROW_LEFT")
    const frame = await panel.frameWith("Credits:")
    expect(quotaCalls).toBeGreaterThan(1)
    expect(frame).toContain("1680")
    expect(frame).not.toContain("% left")
  } finally {
    panel.cleanup()
  }
})

test("credit usage label and the benefits link sit above the credit balance", async () => {
  const panel = await mountUsagePanel({
    initialTab: "usage",
    statsFixture,
    quotaFixture: { credits: { status: "ok", balance: 1680, used: 320, total: 2000 } },
  })
  try {
    const frame = await panel.frameWith("Credits:")
    const lines = frame.split("\n")
    const usageIdx = lines.findIndex((line) => line.includes("Credit usage"))
    const linkIdx = lines.findIndex((line) => line.includes("View benefits"))
    const balanceIdx = lines.findIndex((line) => line.includes("Credits:"))
    expect(usageIdx).toBeGreaterThanOrEqual(0)
    expect(linkIdx).toBe(usageIdx)
    expect(balanceIdx).toBeGreaterThan(usageIdx)

    // Both labels share one row, separated by a visible gap rather than touching.
    const row = lines[usageIdx]
    const usageEnd = row.indexOf("Credit usage") + "Credit usage".length
    const linkStart = row.indexOf("View benefits")
    expect(linkStart - usageEnd).toBeGreaterThanOrEqual(2)

    // The link is rendered in the hyperlink blue, the plain label is not.
    const spans = panel.setup.captureSpans().lines.flatMap((line) => line.spans)
    const linkSpan = spans.find((span) => span.text.includes("View benefits"))
    const usageSpan = spans.find((span) => span.text.includes("Credit usage"))
    expect(linkSpan?.fg.toInts().slice(0, 3)).toEqual([96, 165, 250])
    expect(usageSpan?.fg.toInts().slice(0, 3)).not.toEqual([96, 165, 250])
  } finally {
    panel.cleanup()
  }
})

test("credit balance label and value align with the session duration row", async () => {
  const panel = await mountUsagePanel({
    initialTab: "usage",
    statsFixture: {
      ...statsFixture,
      session: { ...statsFixture.session, durationApi: 7_000, durationWall: 15_000 },
    },
    quotaFixture: { credits: { status: "ok", balance: 1680, used: 320, total: 2000 } },
  })
  try {
    const frame = await panel.frameWith("Credits:")
    const lines = frame.split("\n")
    const balanceLine = lines.find((line) => line.includes("Credits:"))
    const userLine = lines.find((line) => line.includes("Current User"))
    const usageLine = lines.find((line) => line.includes("Credit usage"))
    const apiLine = lines.find((line) => line.includes("Total duration (API):"))
    expect(balanceLine).toBeDefined()
    expect(userLine).toBeDefined()
    expect(usageLine).toBeDefined()
    expect(apiLine).toBeDefined()
    const balanceLabel = balanceLine!.indexOf("Credits:")
    const apiLabel = apiLine!.indexOf("Total duration (API):")
    expect(balanceLabel).toBe(apiLabel)
    expect(balanceLabel).toBe(userLine!.indexOf("Current User"))
    expect(balanceLabel).toBe(usageLine!.indexOf("Credit usage"))
    expect(balanceLine!.indexOf("1680")).toBe(apiLine!.indexOf("7s"))
    expect(frame).not.toContain("% left")
    expect(frame).not.toContain("█")
    expect(frame).not.toContain("░")

    const spans = panel.setup.captureSpans().lines.flatMap((line) => line.spans)
    const fgOf = (text: string) =>
      spans.find((span) => span.text.includes(text))?.fg.toInts().slice(0, 3)
    expect(fgOf("Credits:")).toEqual(fgOf("Total duration (API):"))
  } finally {
    panel.cleanup()
  }
})
