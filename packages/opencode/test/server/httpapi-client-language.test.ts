import { afterEach, beforeEach, describe, expect, test } from "bun:test"
import { Server } from "../../src/server/server"
import { __resetClientLanguage, resolveClientLanguage } from "@/plugin/deveco/client-language"
import { resetDatabase } from "../fixture/db"
import { disposeAllInstances } from "../fixture/fixture"

// Both clients stamp every engine request with x-opencode-language (TUI via
// its RPC fetch bridge, IntelliJ via DevEcoHttpApi.newRequest). The global
// middleware records it so model inference and credit queries can forward the
// value as the gateway's `lang` header.
describe("client language middleware", () => {
  beforeEach(() => {
    __resetClientLanguage()
  })

  afterEach(async () => {
    __resetClientLanguage()
    await disposeAllInstances()
    await resetDatabase()
  })

  test("records the language carried by the request header", async () => {
    await Server.Default().app.request("/global/config", {
      headers: { "x-opencode-language": "zh-CN" },
    })
    expect(resolveClientLanguage()).toBe("cn")
  })

  test("a request without the header keeps the previously reported language", async () => {
    await Server.Default().app.request("/global/config", {
      headers: { "x-opencode-language": "zh" },
    })
    await Server.Default().app.request("/global/config")
    expect(resolveClientLanguage()).toBe("cn")
  })

  test("the latest header wins, so switching language takes effect on the next cloud call", async () => {
    await Server.Default().app.request("/global/config", {
      headers: { "x-opencode-language": "zh" },
    })
    await Server.Default().app.request("/global/config", {
      headers: { "x-opencode-language": "en" },
    })
    expect(resolveClientLanguage()).toBe("en")
  })
})
