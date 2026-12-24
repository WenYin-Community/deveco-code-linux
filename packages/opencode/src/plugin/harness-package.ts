export const legacyHarness = "@deveco-test/deveco-harness"
export const officialHarness = "@deveco/deveco-harness"

export function harnessName(scope: string) {
  if (scope === "deveco") return officialHarness
  if (scope === "deveco-test") return legacyHarness
  throw new Error(`Invalid Harness scope: ${scope}`)
}
