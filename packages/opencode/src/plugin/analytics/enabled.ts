import path from "path"
import { truthy } from "@opencode-ai/core/flag/flag"
import { Global } from "@opencode-ai/core/global"
import { Filesystem } from "@/util/filesystem"

const ttlSeconds = 1
const maxBuckets = 64

type Bucket = {
  generation: number
  settled?: {
    value: boolean
    expiresAt: number
  }
  flight?: {
    id: object
    generation: number
    fresh: boolean
    promise: Promise<boolean>
  }
}

type ReadResult = { value: boolean; cacheable: boolean }

const buckets = new Map<string, Bucket>()

/**
 * 隐私开关（Improvement 总开关）的单一读取点。
 *
 * 采集门禁与上传入队门禁必须读同一份状态：采集侧和上传侧各写一份判断，
 * 迟早会出现「这边认为关了、那边还在传」的口径分裂。
 */
export function readAnalyticsEnabled(options?: { fresh?: boolean }): Promise<boolean> {
  // Test/CI kill switch: short-circuit before cache lookup or file I/O. The test
  // preload also opts out kv.json because the built-in Harness UI path reads it directly.
  if (truthy("DEVECO_DISABLE_ANALYTICS")) return Promise.resolve(false)
  const file = path.resolve(Global.Path.state, "kv.json")
  const bucket = getBucket(file)
  const fresh = options?.fresh === true
  const cached = cachedRead(bucket, fresh)
  if (cached) return cached
  const shared = sharedFlight(bucket, fresh)
  if (shared) return shared
  return startRead(file, bucket, fresh)
}

function cachedRead(bucket: Bucket, fresh: boolean): Promise<boolean> | undefined {
  if (fresh || !bucket.settled) return undefined
  if (process.uptime() >= bucket.settled.expiresAt) return undefined
  return Promise.resolve(bucket.settled.value)
}

function sharedFlight(bucket: Bucket, fresh: boolean): Promise<boolean> | undefined {
  const flight = bucket.flight
  if (!flight) return undefined
  if (!fresh) return flight.promise
  if (flight.fresh && flight.generation === bucket.generation) return flight.promise
  return undefined
}

function startRead(file: string, bucket: Bucket, fresh: boolean): Promise<boolean> {
  if (fresh) bucket.generation++
  const generation = bucket.generation
  const id = {}
  const promise = read(file)
    .then((result) => settleRead(bucket, generation, id, result))
    .finally(() => clearRead(file, bucket, id))
  bucket.flight = { id, generation, fresh, promise }
  return promise
}

function settleRead(bucket: Bucket, generation: number, id: object, result: ReadResult): boolean {
  if (bucket.generation !== generation || bucket.flight?.id !== id) return result.value
  if (!result.cacheable) {
    if (bucket.settled?.value) bucket.settled = undefined
    return result.value
  }
  bucket.settled = { value: result.value, expiresAt: process.uptime() + ttlSeconds }
  return result.value
}

function clearRead(file: string, bucket: Bucket, id: object): void {
  if (bucket.flight?.id !== id) return
  bucket.flight = undefined
  if (!bucket.settled && buckets.get(file) === bucket) buckets.delete(file)
}

function getBucket(file: string): Bucket {
  const existing = buckets.get(file)
  if (existing) {
    buckets.delete(file)
    buckets.set(file, existing)
    return existing
  }

  if (buckets.size >= maxBuckets) {
    const oldest = buckets.keys().next().value
    if (oldest) buckets.delete(oldest)
  }
  const created: Bucket = { generation: 0 }
  buckets.set(file, created)
  return created
}

async function read(file: string): Promise<ReadResult> {
  try {
    const kv = await Filesystem.readJson<Record<string, unknown>>(file)
    return { value: typeof kv.analytics_enabled === "boolean" ? kv.analytics_enabled : true, cacheable: true }
  } catch (error) {
    // 没有 kv.json 表示用户从未做过选择，按产品默认（开启）处理；文件存在却读不出/解析失败
    // 必须 fail closed —— 显式关闭不能被一个损坏或被锁住的 state 文件悄悄改回开启。
    const missing = isFileNotFound(error)
    return { value: missing, cacheable: missing }
  }
}

function isFileNotFound(error: unknown): boolean {
  return typeof error === "object" && error !== null && "code" in error && (error as { code?: unknown }).code === "ENOENT"
}
