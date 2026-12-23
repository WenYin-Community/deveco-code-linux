import { expect, test } from "bun:test"
import { attentionNotificationsEnabled, createFailureHintGate } from "../src/attention"
import type { TuiConfig } from "../src/config"

function config(attention: Partial<TuiConfig.Resolved["attention"]> = {}) {
  return {
    attention: {
      enabled: true,
      notifications: false,
      ...attention,
    },
  } as Pick<TuiConfig.Resolved, "attention">
}

function kv(store: Record<string, unknown>) {
  return {
    get<Value = unknown>(key: string, fallback?: Value) {
      return (key in store ? store[key] : fallback) as Value
    },
  } as any
}

test("requires both attention and notifications", () => {
  expect(attentionNotificationsEnabled(undefined, config())).toBe(false)
  expect(attentionNotificationsEnabled(undefined, config({ notifications: true }))).toBe(true)
  expect(attentionNotificationsEnabled(undefined, config({ enabled: false, notifications: true }))).toBe(false)
})

test("lets runtime KV overrides win over the config", () => {
  expect(attentionNotificationsEnabled(kv({ attention_notifications_enabled: true }), config())).toBe(true)
  expect(
    attentionNotificationsEnabled(
      kv({ attention_notifications_enabled: true, attention_enabled: false }),
      config({ notifications: true }),
    ),
  ).toBe(false)
})

test("shows each failure hint at most once per gate", () => {
  const gate = createFailureHintGate()
  expect(gate("notifications-disabled")).toBe(true)
  expect(gate("notifications-disabled")).toBe(false)
  expect(gate("toast-failed")).toBe(true)
  expect(gate("toast-failed")).toBe(false)
  // Different failure kinds are independent.
  expect(gate("notifications-disabled")).toBe(false)
})

test("a fresh gate (new TUI process/App) starts over", () => {
  const first = createFailureHintGate()
  expect(first("toast-failed")).toBe(true)
  expect(first("toast-failed")).toBe(false)
  const second = createFailureHintGate()
  expect(second("toast-failed")).toBe(true)
})
