import { ProviderAuth } from "@/provider/auth"
import { Config } from "@/config/config"
import { ModelsDev } from "@opencode-ai/core/models-dev"
import { Provider } from "@/provider/provider"
import { refreshConfigForGlobalMutation } from "@/server/config-refresh"

import { mapValues } from "remeda"
import { Effect, Schema } from "effect"
import { HttpServerRequest, HttpServerResponse } from "effect/unstable/http"
import { HttpApiBuilder } from "effect/unstable/httpapi"
import { InstanceHttpApi } from "../api"
import { ProviderAuthApiError } from "../groups/provider"
import { ProviderV2 } from "@opencode-ai/core/provider"

function mapProviderAuthError<A, R>(self: Effect.Effect<A, ProviderAuth.Error, R>) {
  return self.pipe(
    Effect.mapError((error) => {
      if (error instanceof ProviderAuth.OauthMissing) {
        return new ProviderAuthApiError({ name: error._tag, data: { providerID: error.providerID } })
      }
      if (error instanceof ProviderAuth.OauthCodeMissing) {
        return new ProviderAuthApiError({ name: error._tag, data: { providerID: error.providerID } })
      }
      if (error instanceof ProviderAuth.OauthCallbackFailed) {
        return new ProviderAuthApiError({ name: error._tag, data: {} })
      }
      if (error instanceof ProviderAuth.ValidationFailed) {
        return new ProviderAuthApiError({ name: error._tag, data: { field: error.field, message: error.message } })
      }
      return new ProviderAuthApiError({ name: "BadRequest", data: {} })
    }),
  )
}

export const providerHandlers = HttpApiBuilder.group(InstanceHttpApi, "provider", (handlers) =>
  Effect.gen(function* () {
    const cfg = yield* Config.Service
    const provider = yield* Provider.Service
    const svc = yield* ProviderAuth.Service

    const list = Effect.fn("ProviderHttpApi.list")(function* () {
      const config = yield* cfg.get()
      const all = yield* ModelsDev.Service.use((s) => s.get())
      const disabled = new Set(config.disabled_providers ?? [])
      const enabled = config.enabled_providers ? new Set(config.enabled_providers) : undefined
      const filtered: Record<string, (typeof all)[string]> = {}
      for (const [key, value] of Object.entries(all)) {
        if ((enabled ? enabled.has(key) : true) && !disabled.has(key)) filtered[key] = value
      }
      const connected = yield* provider.list()
      // Entries derived straight from models.dev are public catalog data — the
      // toPublicInfo masking round-trip is unnecessary for them (it produced a
      // multi-MB transient JSON string plus a full object copy on every call,
      // during TUI bootstrap and every provider refresh). Only `connected`
      // entries carry credentials and user options, so only those get masked.
      const providers = Object.assign(
        mapValues(filtered, (item) => Provider.fromModelsDevProvider(item)),
        mapValues(connected, Provider.toPublicInfo),
      )
      // Login choices must also exist before a cloud model catalog is available.
      // Keep this entry out of connected/default so it cannot complete setup or select a model.
      const loginProviders: Provider.Info[] = []
      if (!providers.deveco && !disabled.has("deveco") && (!enabled || enabled.has("deveco"))) {
        const methods = yield* svc.methods()
        if (methods.deveco?.some((method) => method.type === "oauth")) {
          loginProviders.push({
            id: ProviderV2.ID.make("deveco"),
            name: "DevEco Code",
            source: "custom",
            env: [],
            options: {},
            models: {},
          })
        }
      }
      return {
        all: [...loginProviders, ...Object.values(providers)],
        default: Provider.defaultModelIDs(providers),
        connected: Object.keys(connected),
      }
    })

    const auth = Effect.fn("ProviderHttpApi.auth")(function* () {
      return yield* svc.methods()
    })

    const refresh = Effect.fn("ProviderHttpApi.refresh")(function* () {
      yield* provider.refresh()
      return yield* list()
    })

    const authorize = Effect.fn("ProviderHttpApi.authorize")(function* (ctx: {
      params: { providerID: ProviderV2.ID }
      payload: ProviderAuth.AuthorizeInput
    }) {
      return yield* mapProviderAuthError(
        svc.authorize({
          providerID: ctx.params.providerID,
          method: ctx.payload.method,
          inputs: ctx.payload.inputs,
        }),
      )
    })

    const authorizeRaw = Effect.fn("ProviderHttpApi.authorizeRaw")(function* (ctx: {
      params: { providerID: ProviderV2.ID }
      request: HttpServerRequest.HttpServerRequest
    }) {
      const body = yield* Effect.orDie(ctx.request.text)
      const payload = yield* Schema.decodeUnknownEffect(Schema.fromJsonString(ProviderAuth.AuthorizeInput))(body).pipe(
        Effect.mapError(() => new ProviderAuthApiError({ name: "BadRequest", data: {} })),
      )
      // Match legacy route behavior: when authorize() resolves without a
      // result (e.g. no further redirect), serialize as JSON `null` instead
      // of an empty body so clients can `.json()` parse the response.
      const result = yield* authorize({ params: ctx.params, payload })
      return HttpServerResponse.jsonUnsafe(result ?? null)
    })

    const callback = Effect.fn("ProviderHttpApi.callback")(function* (ctx: {
      params: { providerID: ProviderV2.ID }
      payload: ProviderAuth.CallbackInput
    }) {
      yield* mapProviderAuthError(
        svc.callback({
          providerID: ctx.params.providerID,
          method: ctx.payload.method,
          code: ctx.payload.code,
        }),
      )
      return true
    })

    const cancel = Effect.fn("ProviderHttpApi.cancel")(function* (ctx: {
      params: { providerID: ProviderV2.ID }
    }) {
      yield* mapProviderAuthError(svc.cancel({ providerID: ctx.params.providerID }))
      return true
    })

    const deleteModel = Effect.fn("ProviderHttpApi.deleteModel")(function* (ctx: {
      params: { providerID: ProviderV2.ID; modelID: string }
    }) {
      const result = yield* cfg.deleteProviderModelGlobal(ctx.params.providerID, ctx.params.modelID)
      if (result.changed) {
        // Read-your-writes: this instance's caches drop before the response
        // so the next prompt reflects the deletion; other instances refresh
        // detached (see refreshConfigForGlobalMutation).
        yield* refreshConfigForGlobalMutation()
      }
      return result.changed
    })

    const deleteProvider = Effect.fn("ProviderHttpApi.deleteProvider")(function* (ctx: {
      params: { providerID: ProviderV2.ID }
    }) {
      const result = yield* cfg.deleteProviderGlobal(ctx.params.providerID)
      if (result.changed) {
        yield* refreshConfigForGlobalMutation()
      }
      return result.changed
    })

    return handlers
      .handle("list", list)
      .handle("refresh", refresh)
      .handle("auth", auth)
      .handleRaw("authorize", authorizeRaw)
      .handle("callback", callback)
      .handle("cancel", cancel)
      .handle("deleteModel", deleteModel)
      .handle("deleteProvider", deleteProvider)
  }),
)
