// Agent names the product reserves for internal flows.
//
// The name is not only a configuration key: it travels to the model gateway as
// the `x-deveco-agent` header, so renaming one of these silently changes the
// cloud-side attribution instead of failing to compile. Keep the definition in
// one place and import it from every producer.
export const MEMORY_AGENT = "memory"

// Product-internal agents run on behalf of the product (memory extraction,
// consolidation, skill review) rather than a user turn. Their failures are
// diagnostics, not conversation outcomes: every user-facing channel must be
// able to tell them apart without parsing session titles, so the set and its
// guard live next to the names themselves.
export const INTERNAL_AGENTS: ReadonlySet<string> = new Set([MEMORY_AGENT])

export function isInternalAgent(name: string | undefined): boolean {
  return name !== undefined && INTERNAL_AGENTS.has(name)
}
