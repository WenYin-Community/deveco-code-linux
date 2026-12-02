import { afterEach, describe, expect, test } from "bun:test"
import {
  CLIENT_LANGUAGE_HEADER,
  __resetClientLanguage,
  normalizeLanguage,
  reportClientLanguage,
  resolveClientLanguage,
} from "@/plugin/deveco/client-language"

afterEach(() => {
  __resetClientLanguage()
})

describe("normalizeLanguage — 任意 locale 形态归一到云端两值契约", () => {
  test("中间件读取的 header 名为小写 x-opencode-language", () => {
    expect(CLIENT_LANGUAGE_HEADER).toBe("x-opencode-language")
  })

  test("中文变体统一为 cn（云端契约值，不是 zh）", () => {
    expect(normalizeLanguage("cn")).toBe("cn")
    expect(normalizeLanguage("CN")).toBe("cn")
    expect(normalizeLanguage("zh")).toBe("cn")
    expect(normalizeLanguage("zh_CN")).toBe("cn")
    expect(normalizeLanguage("zh-CN")).toBe("cn")
    expect(normalizeLanguage("zh-Hans-CN")).toBe("cn")
    expect(normalizeLanguage("ZH")).toBe("cn")
  })

  test("英文及其他语言统一为 en，与 bundle 回退一致", () => {
    expect(normalizeLanguage("en")).toBe("en")
    expect(normalizeLanguage("en-US")).toBe("en")
    expect(normalizeLanguage("ja")).toBe("en")
    expect(normalizeLanguage("")).toBe("en")
    expect(normalizeLanguage(undefined)).toBe("en")
    expect(normalizeLanguage("  ")).toBe("en")
  })
})

describe("resolveClientLanguage — 云端请求语言解析", () => {
  test("未上报时回退 en，与原硬编码行为一致", () => {
    expect(resolveClientLanguage()).toBe("en")
  })

  test("上报后立即生效（含 TUI 直接上报 cn），模拟 IDE/TUI 切换语言", () => {
    reportClientLanguage("zh-CN")
    expect(resolveClientLanguage()).toBe("cn")
    reportClientLanguage("en")
    expect(resolveClientLanguage()).toBe("en")
    reportClientLanguage("cn")
    expect(resolveClientLanguage()).toBe("cn")
    // 空值不上报，保留上一次有效语言
    reportClientLanguage("")
    reportClientLanguage(undefined)
    expect(resolveClientLanguage()).toBe("cn")
  })
})
