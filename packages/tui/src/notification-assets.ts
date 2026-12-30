import { resolveVendorDir } from "@opencode-ai/core/installation/vendor-path"
import { existsSync } from "node:fs"
import { win32 } from "node:path"

export function resolveNotificationAsset(
  name: "notify_shim.dll" | "deveco-code.ico",
  vendorDir = resolveVendorDir(),
  exists: (path: string) => boolean = existsSync,
): string | undefined {
  // Without an installed version, the ~/.local/bin launcher falls back to the shared ~/.local/vendor.
  const root = win32.dirname(win32.normalize(vendorDir))
  if (win32.basename(root).toLowerCase() === ".local") return undefined
  const candidate = win32.join(vendorDir, "notifications", name)
  return exists(candidate) ? candidate : undefined
}
