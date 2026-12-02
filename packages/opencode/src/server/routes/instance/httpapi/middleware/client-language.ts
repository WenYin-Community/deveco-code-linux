import { Effect } from "effect"
import { HttpRouter, HttpServerRequest } from "effect/unstable/http"
import { CLIENT_LANGUAGE_HEADER, reportClientLanguage } from "@/plugin/deveco/client-language"

// Runs before every route, including the TUI's RPC fetch bridge and the IDE's
// HTTP client, so the language is already recorded when a handler or a later
// background job (title/login reporting, credit refresh) builds a cloud request.
export const clientLanguageLayer = HttpRouter.middleware(
  (effect) =>
    Effect.gen(function* () {
      const request = yield* HttpServerRequest.HttpServerRequest
      reportClientLanguage(request.headers[CLIENT_LANGUAGE_HEADER])
      return yield* effect
    }),
  { global: true },
)
