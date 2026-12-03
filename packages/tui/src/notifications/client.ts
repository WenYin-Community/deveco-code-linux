import { InstallationVersion } from "@opencode-ai/core/installation/version"
import { normalizeResponse } from "./model"

const endpoint = "https://cn.devecostudio.huawei.com/sse/codeGenie/notification"

export async function fetchNotifications(signal: AbortSignal, language: string) {
  const url = new URL(endpoint)
  url.searchParams.set("clientName", "deveco-code")
  url.searchParams.set("clientVersion", InstallationVersion)
  const response = await fetch(url, { method: "GET", signal, headers: { lang: language } })
  if (!response.ok) throw new Error(`Notification request failed: ${response.status}`)
  const parsed = normalizeResponse(await response.json())
  if (!parsed) throw new Error("Invalid notification response")
  return parsed
}
