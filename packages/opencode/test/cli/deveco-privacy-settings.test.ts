import { afterAll, expect, test } from "bun:test"
import path from "path"
import { mkdtemp, writeFile } from "fs/promises"
import os from "os"
import { Flock } from "@opencode-ai/core/util/flock"
import { Global } from "@opencode-ai/core/global"
import { ANALYTICS_ENABLED_KEY, TOOL_IMPROVEMENT_ENABLED_KEY, readPrivacyBoolean } from "@/cli/deveco-privacy-settings"
import { readAnalyticsEnabled } from "@/plugin/analytics/enabled"

// The preload sets DEVECO_DISABLE_ANALYTICS for the whole worker; the gate
// assertions below exercise the kv.json defaults underneath that kill switch.
const originalDisable = process.env.DEVECO_DISABLE_ANALYTICS
delete process.env.DEVECO_DISABLE_ANALYTICS

afterAll(() => {
  if (originalDisable === undefined) delete process.env.DEVECO_DISABLE_ANALYTICS
  else process.env.DEVECO_DISABLE_ANALYTICS = originalDisable
})

test("privacy settings use independent defaults", async () => {
  const state = await mkdtemp(path.join(os.tmpdir(), "deveco-privacy-"))
  expect(await readPrivacyBoolean(ANALYTICS_ENABLED_KEY, true, state)).toBe(true)
  expect(await readPrivacyBoolean(TOOL_IMPROVEMENT_ENABLED_KEY, true, state)).toBe(true)
})

test("an explicit false value is preserved", async () => {
  const state = await mkdtemp(path.join(os.tmpdir(), "deveco-privacy-"))
  await writeFile(
    path.join(state, "kv.json"),
    JSON.stringify({
      analytics_enabled: true,
      deveco_tool_improvement_enabled: false,
    }),
  )
  expect(await readPrivacyBoolean(TOOL_IMPROVEMENT_ENABLED_KEY, true, state)).toBe(false)
})

test("privacy reads do not wait for the TUI writer lock", async () => {
  const state = await mkdtemp(path.join(os.tmpdir(), "deveco-privacy-"))
  const file = path.join(state, "kv.json")
  await writeFile(file, JSON.stringify({ analytics_enabled: true }))
  await using _ = await Flock.acquire(`tui-kv:${file}`)

  const result = await Promise.race([
    readPrivacyBoolean(ANALYTICS_ENABLED_KEY, false, state),
    Bun.sleep(500).then(() => "timeout" as const),
  ])

  expect(result).toBe(true)
})

test("a corrupt kv.json fails closed at the collection gate but fails open for the settings reader", async () => {
  // readAnalyticsEnabled 没有参数，固定读 Global.Path.state，所以只能改写它来指向临时目录；
  // finally 保证断言失败时也会还原，不会把临时目录泄漏给同一 worker 里后续读 state 的用例。
  const originalState = Global.Path.state
  const state = await mkdtemp(path.join(os.tmpdir(), "deveco-privacy-"))
  try {
    Global.Path.state = state
    await writeFile(path.join(state, "kv.json"), "{not json")
    // 同一份损坏文件得出相反结论不是 bug，而是两边有意的失败方向不同：
    // - 采集门禁 fail closed：用户显式关闭采集后，一个损坏（或被锁住）的 state 文件不能悄悄把它改回开启，
    //   宁可不上报也不能越过用户已表达的关闭意愿；
    // - 设置读取 fail open：readPrivacyBoolean 只在用户没做过选择时才用 fallback 补默认值，
    //   读不出来就退回默认值只为不让设置界面出错，它不承担门禁职责。
    // 不要为了"统一"把任意一边改成和另一边一致。
    expect(await readAnalyticsEnabled()).toBe(false)
    expect(await readPrivacyBoolean(ANALYTICS_ENABLED_KEY, true, state)).toBe(true)
  } finally {
    Global.Path.state = originalState
  }
})

test("a missing kv.json keeps the collection gate and the settings reader on the same default", async () => {
  const originalState = Global.Path.state
  const state = await mkdtemp(path.join(os.tmpdir(), "deveco-privacy-"))
  try {
    Global.Path.state = state
    // 文件不存在 = 用户从未做过选择：这里两边必须一致，都按产品默认（开启）处理。
    // 门禁只对「文件存在却读不出」fail closed，不把「还没有文件」当成损坏。
    expect(await readAnalyticsEnabled()).toBe(true)
    expect(await readPrivacyBoolean(ANALYTICS_ENABLED_KEY, true, state)).toBe(true)
  } finally {
    Global.Path.state = originalState
  }
})
