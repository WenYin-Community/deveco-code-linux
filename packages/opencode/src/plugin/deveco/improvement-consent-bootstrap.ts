import type { Hooks } from "@opencode-ai/plugin"
import { getCurrentImprovementConsent } from "./improvement-consent"
import { logWarn } from "./log"

// Claim the legacy device setting for the account present at project startup.
// Waiting until the first inference request could give it to a different account.
export async function ImprovementConsentBootstrapPlugin(): Promise<Hooks> {
  await getCurrentImprovementConsent().catch((error) => {
    logWarn("failed to resolve improvement consent at startup", {
      service: "deveco",
      error: error instanceof Error ? error.name : "unknown",
    })
  })
  return {}
}
