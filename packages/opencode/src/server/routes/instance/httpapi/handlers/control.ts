import { Auth } from "@/auth"
import { UnknownError } from "../errors"

import { Effect } from "effect"
import { HttpApiBuilder } from "effect/unstable/httpapi"
import { RootHttpApi } from "../api"
import { LogInput } from "../groups/control"
import { ProviderV2 } from "@opencode-ai/core/provider"

export const controlHandlers = HttpApiBuilder.group(RootHttpApi, "control", (handlers) =>
  Effect.gen(function* () {
    const auth = yield* Auth.Service

    const authList = Effect.fn("ControlHttpApi.authList")(function* () {
      const saved = yield* auth.all().pipe(Effect.mapError(() => new UnknownError({ message: "Unable to load saved credentials." })))
      return Object.entries(saved).map(([providerID, info]) => ({
        providerID,
        type: info.type,
        removable: !process.env.DEVECO_AUTH_CONTENT,
        ...("isRealName" in info ? { isRealName: info.isRealName } : {}),
      }))
    })

    const authSet = Effect.fn("ControlHttpApi.authSet")(function* (ctx: {
      params: { providerID: ProviderV2.ID }
      payload: Auth.Info
    }) {
      yield* auth.set(ctx.params.providerID, ctx.payload).pipe(Effect.orDie)
      return true
    })

    const authRemove = Effect.fn("ControlHttpApi.authRemove")(function* (ctx: {
      params: { providerID: ProviderV2.ID }
    }) {
      yield* auth.remove(ctx.params.providerID).pipe(Effect.orDie)
      return true
    })

    const loginReport = Effect.fn("ControlHttpApi.loginReport")(function* (ctx: {
      params: { providerID: ProviderV2.ID }
      payload: { jwt: string; accessToken: string }
    }) {
      if (ctx.params.providerID !== "deveco") return false
      const { reportHostLoginStatus } = yield* Effect.promise(() => import("@/plugin/deveco/usage-report"))
      return yield* Effect.promise((): Promise<boolean> => reportHostLoginStatus(ctx.payload.jwt, ctx.payload.accessToken))
    })

    const hostCredentials = Effect.fn("ControlHttpApi.hostCredentials")(function* (ctx: {
      params: { providerID: ProviderV2.ID }
      payload: { jwt: string; accessToken: string }
    }) {
      if (ctx.params.providerID !== "deveco") return false
      const { HostCredentials } = yield* Effect.promise(() => import("@/plugin/deveco/host-credentials"))
      return yield* Effect.promise((): Promise<boolean> => HostCredentials.synchronize({ jwt: ctx.payload.jwt, access: ctx.payload.accessToken }))
    })

    const hostRefresh = Effect.fn("ControlHttpApi.hostRefresh")(function* (ctx: {
      params: { providerID: ProviderV2.ID }
      payload: { jwt: string; expectedAccess: string }
    }) {
      if (ctx.params.providerID !== "deveco") return null
      const { HostCredentials } = yield* Effect.promise(() => import("@/plugin/deveco/host-credentials"))
      return (yield* Effect.promise(() => HostCredentials.valid(ctx.payload))) ?? null
    })

    const log = Effect.fn("ControlHttpApi.log")(function* (ctx: { payload: typeof LogInput.Type }) {
      const write =
        ctx.payload.level === "debug"
          ? Effect.logDebug
          : ctx.payload.level === "info"
            ? Effect.logInfo
            : ctx.payload.level === "warn"
              ? Effect.logWarning
              : Effect.logError
      yield* write(ctx.payload.message).pipe(Effect.annotateLogs(ctx.payload.extra ?? {}))
      return true
    })

    return handlers
      .handle("authList", authList)
      .handle("authSet", authSet)
      .handle("authRemove", authRemove)
      .handle("loginReport", loginReport)
      .handle("hostCredentials", hostCredentials)
      .handle("hostRefresh", hostRefresh)
      .handle("log", log)
  }),
)
