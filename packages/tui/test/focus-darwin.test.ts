import { expect, test } from "bun:test"
import { decideDarwinFocus, createDarwinFocusProbe, type DarwinFocusApi } from "../src/focus-darwin"

function fakeApi(input: { frontmost?: string | undefined }): DarwinFocusApi {
  return { frontmostBundleId: () => input.frontmost }
}

test("frontmost Terminal.app reports focused", () => {
  expect(decideDarwinFocus(fakeApi({ frontmost: "com.apple.Terminal" }))).toEqual({
    focused: true,
    reason: "frontmost-terminal",
  })
})

test("frontmost iTerm2 reports focused", () => {
  expect(decideDarwinFocus(fakeApi({ frontmost: "com.googlecode.iterm2" }))).toEqual({
    focused: true,
    reason: "frontmost-terminal",
  })
})

test("frontmost unrelated app reports blurred so the alert is delivered", () => {
  expect(decideDarwinFocus(fakeApi({ frontmost: "com.apple.Safari" }))).toEqual({
    focused: false,
    reason: "frontmost-other",
  })
})

test("no frontmost app reports blurred", () => {
  expect(decideDarwinFocus(fakeApi({ frontmost: undefined }))).toEqual({
    focused: false,
    reason: "no-frontmost",
  })
})

test("createDarwinFocusProbe suppresses for a known terminal bundle", async () => {
  const probe = createDarwinFocusProbe({ api: fakeApi({ frontmost: "com.apple.Terminal" }) })
  expect(await probe.probe()).toEqual({ focused: true, reason: "frontmost-terminal" })
})

test("createDarwinFocusProbe delivers for an unrelated frontmost app", async () => {
  const probe = createDarwinFocusProbe({ api: fakeApi({ frontmost: "com.apple_finder" }) })
  expect(await probe.probe()).toEqual({ focused: false, reason: "frontmost-other" })
})

test("createDarwinFocusProbe maps api exceptions to undefined (caller fails open)", async () => {
  const probe = createDarwinFocusProbe({
    api: {
      frontmostBundleId: () => {
        throw new Error("ffi exploded")
      },
    },
  })
  expect(await probe.probe()).toEqual({ focused: undefined, reason: "probe-error" })
})
