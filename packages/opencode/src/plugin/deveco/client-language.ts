/**
 * Header both clients send on every engine request: the TUI through its RPC
 * fetch bridge, the IntelliJ plugin through its HTTP client. The cloud gateway
 * reads the resolved value as its `lang` header.
 */
export const CLIENT_LANGUAGE_HEADER = "x-opencode-language"

export type ClientLanguage = "cn" | "en"

/**
 * Normalizes any locale-shaped input to the two-value cloud contract. The
 * gateway spells Chinese `cn` (not `zh`); both spellings and every Chinese
 * locale variant map to it, everything else maps to English.
 */
export function normalizeLanguage(value: string | undefined): ClientLanguage {
  const tag = value?.toLowerCase().trim()
  if (!tag) return "en"
  return tag === "cn" || tag.startsWith("zh") ? "cn" : "en"
}

/**
 * Process-wide language the client last reported through the HTTP middleware.
 * Every client request refreshes it, so a language switch in the TUI or the IDE
 * takes effect on the next cloud call. Absent or unknown values fall back to
 * English, which is the pre-existing behaviour of the hard-coded `lang: "en"`.
 */
let reported: ClientLanguage | undefined

export function reportClientLanguage(value: string | undefined) {
  if (value) reported = normalizeLanguage(value)
}

export function __resetClientLanguage() {
  reported = undefined
}

/** Resolves the language for an outgoing cloud request. */
export function resolveClientLanguage(): ClientLanguage {
  return reported ?? "en"
}
