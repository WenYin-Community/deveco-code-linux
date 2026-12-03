export * as Database from "./database"

import { EffectDrizzleSqlite } from "@opencode-ai/effect-drizzle-sqlite"
import { layer as sqliteLayer } from "#sqlite"
import { Context, Effect, Layer } from "effect"
import { Global } from "../global"
import { Runtime } from "../runtime"
import { Flag } from "../flag/flag"
import { isAbsolute, join } from "path"
import { DatabaseMigration } from "./migration"
import { InstallationChannel } from "../installation/version"
import { LayerNode } from "../effect/layer-node"

const makeDatabase = EffectDrizzleSqlite.makeWithDefaults()
type DatabaseShape = Effect.Success<typeof makeDatabase>

export interface Interface {
  db: DatabaseShape
  filename: string
}

class Filename extends Context.Service<Filename, string>()("@opencode/v2/storage/Database.Filename") {}

export class Service extends Context.Service<Service, Interface>()("@opencode/v2/storage/Database") {}

export const layer = Layer.effect(
  Service,
  Effect.gen(function* () {
    const db = yield* makeDatabase

    yield* db.run("PRAGMA journal_mode = WAL")
    yield* db.run("PRAGMA synchronous = NORMAL")
    yield* db.run("PRAGMA busy_timeout = 5000")
    // 16MB page-cache ceiling (was 64MB): idle sessions barely use it, but
    // heavy DB phases grow to whatever the pragma allows and never shrink.
    yield* db.run("PRAGMA cache_size = -16000")
    yield* db.run("PRAGMA foreign_keys = ON")
    yield* db.run("PRAGMA wal_checkpoint(PASSIVE)")
    yield* DatabaseMigration.apply(db)

    return { db, filename: yield* Filename }
  }).pipe(Effect.orDie),
)

export function layerFromPath(filename: string) {
  return layer.pipe(Layer.provide(Layer.mergeAll(sqliteLayer({ filename }), Layer.succeed(Filename, filename))))
}

export function path() {
  if (Flag.DEVECO_DB && Runtime.current.mode === "default") {
    if (Flag.DEVECO_DB === ":memory:" || isAbsolute(Flag.DEVECO_DB)) return Flag.DEVECO_DB
    return join(Global.Path.data, Flag.DEVECO_DB)
  }
  if (
    ["alpha", "latest", "beta", "prod"].includes(InstallationChannel) ||
    process.env.DEVECO_DISABLE_CHANNEL_DB === "1" ||
    process.env.DEVECO_DISABLE_CHANNEL_DB === "true"
  )
    return join(Global.Path.data, "deveco.db")
  return join(Global.Path.data, `deveco-${InstallationChannel.replace(/[^a-zA-Z0-9._-]/g, "-")}.db`)
}

export const defaultLayer = Layer.unwrap(
  Effect.gen(function* () {
    return layerFromPath(path())
  }),
).pipe(Layer.provide(Global.defaultLayer))

export const node = LayerNode.make(layerFromPath(path()), [])
