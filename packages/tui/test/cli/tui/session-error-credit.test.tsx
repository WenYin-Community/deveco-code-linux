/** @jsxImportSource @opentui/solid */
import { afterAll, expect, test } from "bun:test"
import { testRender } from "@opentui/solid"
import { mkdir } from "node:fs/promises"
import path from "node:path"
import { ThemeProvider } from "../../../src/context/theme"
import { I18nProvider } from "../../../src/i18n"
import { KVProvider } from "../../../src/context/kv"
import { TuiConfigProvider } from "../../../src/config"
import { SessionError } from "../../../src/routes/session/session-error"
import { registerDevEcoExtensions, resetDevEcoExtensions } from "../../../src/deveco-extensions"
import { TestTuiContexts } from "../../fixture/tui-environment"
import { createTuiResolvedConfig } from "../../fixture/tui-runtime"
import { tmpdir } from "../../fixture/fixture"
import { creditExtensions } from "../../fixture/credit-extensions"

// The production matcher lives in packages/opencode (cli/deveco-ui/register.ts,
// tested there); this fixture mirrors its contract so the TUI wiring is covered
// without importing across packages. It is shared with the unit suite so the two
// cannot drift from each other or from production.
registerDevEcoExtensions(creditExtensions)

// registerDevEcoExtensions merges into module-global state; undo it so later
// test files in this process see a clean extension registry.
afterAll(() => {
  resetDevEcoExtensions()
})

async function renderSessionError(error: unknown, needle: string, providerID = "deveco") {
  const root = await tmpdir()
  const state = path.join(root.path, "state")
  await mkdir(state, { recursive: true })
  await Bun.write(path.join(state, "kv.json"), "{}")
  const config = createTuiResolvedConfig({ keybinds: {}, leader_timeout: 1000 })
  const setup = await testRender(() => (
    <TestTuiContexts directory={root.path} paths={{ home: root.path, state, worktree: root.path }}>
      <TuiConfigProvider config={config}>
        <KVProvider>
          <ThemeProvider mode="dark">
            <I18nProvider>
              <SessionError error={error as never} providerID={providerID} onCreate={() => {}} />
            </I18nProvider>
          </ThemeProvider>
        </KVProvider>
      </TuiConfigProvider>
    </TestTuiContexts>
  ))
  try {
    // An empty needle means "assert on the first frame" (nothing should
    // render); otherwise poll like the usage-panel fixture until the needle
    // appears — async providers (KV read, i18n init) settle over frames.
    const start = Date.now()
    for (;;) {
      await setup.renderOnce()
      const frame = setup.captureCharFrame()
      if (!needle || frame.includes(needle)) return frame
      if (Date.now() - start > 3000) return frame
      await Bun.sleep(20)
    }
  } finally {
    setup.renderer.destroy()
  }
}

test("credit-exhausted errors render the localized line, not the raw cloud message", async () => {
  const frame = await renderSessionError(
    { name: "APIError", data: { message: "积分已耗尽，请充值后继续使用 (insufficient_credit)", isRetryable: false } },
    "Credits exhausted — top up to continue",
  )
  expect(frame).toContain("Credits exhausted — top up to continue")
  expect(frame).not.toContain("insufficient_credit")
})

test("non-credit errors keep showing the backend message verbatim", async () => {
  const frame = await renderSessionError(
    { name: "APIError", data: { message: "429 Too Many Requests: rate limit exceeded", isRetryable: true } },
    "429 Too Many Requests",
  )
  expect(frame).toContain("429 Too Many Requests: rate limit exceeded")
})

test("aborted messages render nothing", async () => {
  const frame = await renderSessionError({ name: "MessageAbortedError", data: { message: "aborted" } }, "")
  expect(frame.trim()).toBe("")
})

test("the real CreditInsufficient event displays the cloud message verbatim", async () => {
  const message = "您的AI积分不足，请领取权益后重试"
  const frame = await renderSessionError(
    {
      name: "APIError",
      data: {
        message,
        isRetryable: false,
        responseBody: JSON.stringify({ type: "error", error: { code: "403", type: "CreditInsufficient", message } }),
      },
    },
    message,
  )
  expect(frame).toContain(message)
})

test("a CreditExhausted body without the legacy marker still renders the friendly card", async () => {
  const message = "账户额度状态异常，请稍后再试"
  const frame = await renderSessionError(
    {
      name: "APIError",
      data: {
        message,
        isRetryable: false,
        responseBody: JSON.stringify({ type: "error", error: { code: "403", type: "CreditExhausted", message } }),
      },
    },
    message,
  )
  // The structured type decides, so the marker-less cloud text is the card body
  // rather than a generic error line.
  expect(frame).toContain(message)
})

test("a third-party quota error is never mistaken for credit exhaustion", async () => {
  const marker = "credit exhausted for this account"
  const frame = await renderSessionError(
    {
      name: "APIError",
      data: { message: `429 Too Many Requests: ${marker}`, isRetryable: true },
    },
    marker,
    "third-party",
  )
  expect(frame).toContain(marker)
  expect(frame).not.toContain("Credits exhausted")
})

test("the async prompt admission failure renders the localized line, not the backend text", async () => {
  // Whatever the backend puts in the message, the ref decides the copy: this fixture
  // stands in for a diagnostic that must never reach the card.
  const backendText = "prompt failed: Cause.pretty(cause) diagnostic dump"
  const frame = await renderSessionError(
    { name: "UnknownError", data: { message: backendText, ref: "prompt_async_failed" } },
    "Request failed. Check the logs for details.",
  )

  expect(frame).toContain("Request failed. Check the logs for details.")
  expect(frame).not.toContain("diagnostic dump")
})

test("a structured CreditExhausted body is a card even for a third-party provider id", async () => {
  // The gateway body carries the type, so a stale or wrong provider id must not push the
  // failure into the generic raw-text line. The fixture carries no usable cloud message,
  // so only the credit path can produce the localized line.
  const localized = "Credits exhausted — top up to continue"
  const frame = await renderSessionError(
    {
      name: "APIError",
      data: {
        isRetryable: false,
        responseBody: JSON.stringify({ type: "error", error: { code: "403", type: "CreditExhausted" } }),
      },
    },
    localized,
    "third-party",
  )
  expect(frame).toContain(localized)
  expect(frame).not.toContain("CreditExhausted")
})
