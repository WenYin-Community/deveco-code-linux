import path from "path"
import { Flock } from "@opencode-ai/core/util/flock"
import { Global } from "@opencode-ai/core/global"
import { Filesystem } from "@/util/filesystem"

/**
 * 隐私开关（Improvement 总开关）的单一读取点。
 *
 * 采集门禁与上传入队门禁必须读同一份状态：采集侧和上传侧各写一份判断，
 * 迟早会出现「这边认为关了、那边还在传」的口径分裂。
 */
export async function readAnalyticsEnabled(): Promise<boolean> {
  const file = path.join(Global.Path.state, "kv.json")
  try {
    // Use a dedicated lock key to avoid contention with the TUI KVProvider
    // which uses `tui-kv:` as its lock prefix.
    const kv = await Flock.withLock(`analytics-kv:${file}`, () => Filesystem.readJson<Record<string, unknown>>(file))
    return typeof kv.analytics_enabled === "boolean" ? kv.analytics_enabled : true
  } catch (error) {
    // 没有 kv.json 表示用户从未做过选择，按产品默认（开启）处理；文件存在却读不出/解析失败
    // 必须 fail closed —— 显式关闭不能被一个损坏或被锁住的 state 文件悄悄改回开启。
    return isFileNotFound(error) ? true : false
  }
}

function isFileNotFound(error: unknown): boolean {
  return typeof error === "object" && error !== null && "code" in error && (error as { code?: unknown }).code === "ENOENT"
}
