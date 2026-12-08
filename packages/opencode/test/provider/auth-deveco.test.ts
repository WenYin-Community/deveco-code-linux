import { afterAll, beforeEach, describe, expect, spyOn } from "bun:test"
import { Effect, Layer } from "effect"
import { ProviderV2 } from "@opencode-ai/core/provider"
import { Auth } from "@/auth"
import { ProviderAuth } from "@/provider/auth"
import { Plugin } from "@/plugin"
import * as storage from "@/plugin/deveco/storage"
import * as usageReport from "@/plugin/deveco/usage-report"
import * as agreementSync from "@/cli/deveco-agreement-sync"
import { testEffect } from "../lib/effect"

const saveAuthToDiskSpy = spyOn(storage, "saveAuthToDisk")
const reportLoginStatusSpy = spyOn(usageReport, "reportLoginStatus")
const resetAgreementCheckSpy = spyOn(agreementSync, "resetAgreementCheck")
const startAgreementSyncSpy = spyOn(agreementSync, "startAgreementSync")

const it = testEffect(
  ProviderAuth.layer.pipe(
    Layer.provide(Auth.defaultLayer),
    Layer.provide(
      Layer.mock(Plugin.Service, {
        init: () => Effect.void,
        list: () =>
          Effect.succeed([
            {
              auth: {
                provider: "deveco",
                methods: [
                  {
                    type: "oauth" as const,
                    label: "Test developer account",
                    authorize: () =>
                      Promise.resolve({
                        url: "",
                        instructions: "",
                        method: "auto" as const,
                        callback: () =>
                          Promise.resolve({
                            type: "success" as const,
                            provider: "deveco",
                            access: "access-token",
                            refresh: "refresh-token",
                            expires: Date.now() + 60_000,
                            isRealName: true,
                          }),
                      }),
                  },
                ],
              },
            },
          ]),
      }),
    ),
  ),
)

beforeEach(() => {
  saveAuthToDiskSpy.mockReset().mockResolvedValue(undefined)
  reportLoginStatusSpy.mockReset().mockResolvedValue(true)
  resetAgreementCheckSpy.mockReset()
  startAgreementSyncSpy.mockReset()
})

afterAll(() => {
  saveAuthToDiskSpy.mockRestore()
  reportLoginStatusSpy.mockRestore()
  resetAgreementCheckSpy.mockRestore()
  startAgreementSyncSpy.mockRestore()
})

describe("DevEco OAuth persistence", () => {
  it.instance("reports login only after the existing credential save succeeds", () =>
    Effect.gen(function* () {
      const providerAuth = yield* ProviderAuth.Service
      const providerID = ProviderV2.ID.make("deveco")
      yield* providerAuth.authorize({ providerID, method: 0 })
      yield* providerAuth.callback({ providerID, method: 0 })

      expect(saveAuthToDiskSpy).toHaveBeenCalledTimes(1)
      expect(reportLoginStatusSpy).toHaveBeenCalledTimes(1)
      expect(saveAuthToDiskSpy.mock.invocationCallOrder[0]).toBeLessThan(
        reportLoginStatusSpy.mock.invocationCallOrder[0]!,
      )
    }),
  )

  it.instance("does not report login when the credential save fails", () =>
    Effect.gen(function* () {
      const providerAuth = yield* ProviderAuth.Service
      const providerID = ProviderV2.ID.make("deveco")
      saveAuthToDiskSpy.mockRejectedValue(new Error("disk full"))
      yield* providerAuth.authorize({ providerID, method: 0 })
      const exit = yield* providerAuth.callback({ providerID, method: 0 }).pipe(Effect.exit)

      expect(exit._tag).toBe("Failure")
      expect(reportLoginStatusSpy).not.toHaveBeenCalled()
    }),
  )
})
