// Agent names the product reserves for internal flows.
//
// The name is not only a configuration key: it travels to the model gateway as
// the `x-deveco-agent` header, so renaming one of these silently changes the
// cloud-side attribution instead of failing to compile. Keep the definition in
// one place and import it from every producer.
export const MEMORY_AGENT = "memory"
