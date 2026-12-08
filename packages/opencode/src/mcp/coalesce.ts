export * as McpCoalesce from "./coalesce"

interface InFlight {
  payload: string
  promise: Promise<unknown>
}

const inflight = new Map<string, InFlight>()

// Per-server single flight (design doc §10.3). An operation already in flight
// for the same key with the same payload joins the first result — a premature
// client timeout and retry cannot spawn a second connection attempt. A
// different payload waits for the in-flight one, then runs: same-name
// operations serialize, so a DELETE never closes a connection another request
// is still building.
export function singleFlight<A>(key: string, payload: string, run: () => Promise<A>): Promise<A> {
  const existing = inflight.get(key)
  if (existing && existing.payload === payload) return existing.promise as Promise<A>
  const settled = existing?.promise.then(
    () => {},
    () => {},
  )
  const promise = (settled ?? Promise.resolve()).then(run)
  const entry: InFlight = { payload, promise }
  inflight.set(key, entry)
  const cleanup = () => {
    if (inflight.get(key) === entry) inflight.delete(key)
  }
  promise.then(cleanup, cleanup)
  return promise
}
