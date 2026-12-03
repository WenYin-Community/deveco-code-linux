// Re-exports: preserve the original public API of plugin/deveco.ts so that
// existing `import { ... } from "@/plugin/deveco"` statements continue to work
// unchanged after the file was split into focused submodules.

export { DevEcoAuthPlugin } from "./auth-plugin"
export { devecoAuth, DevEcoAuth } from "./auth"
export { hasDevecoOAuthEntry, saveAuthToDisk, loadIsRealNameFromDisk } from "./storage"
export { ensureValidToken, __resetTokenRefreshState, startAuthWatcher, stopAuthWatcher } from "./token-refresh"
export { sessionChatIdMap } from "./session"
export { ACCESS_TOKEN_EXPIRES_MS, PROVIDER_ID } from "./types"
export type { DevEcoSession, LoginResult, UserInfo } from "./types"
export {
  regionPolicy,
  MAINLAND_CHINA_ONLY_MESSAGE,
  CHINA_ACCOUNT_ONLY_MESSAGE,
  ACCOUNT_REGION_UNVERIFIED_MESSAGE,
} from "./region-policy"
export type { RegionAccessResult } from "./region-policy"
export { UnsupportedRegionError } from "./errors"
