export interface UserInfo {
  userId: string
  userName: string
  accessToken: string
  refreshToken: string
  jwtToken: string
  countryCode: string
  language: string
  isRealName: boolean
  teamList?: Map<string, string>
  currentTeamId?: string
}

export interface LoginResult {
  success: boolean
  cancelled?: boolean
  userInfo?: UserInfo
  error?: string
  unsupportedRegion?: boolean
}

export type AccountRegionStatus = "supported" | "unsupported" | "unverified"

export interface TokenCheckResponse {
  status: boolean
  userInfo?: {
    accessToken: string
    refreshToken?: string
    nationalCode: string
    realName: boolean | string
  }
}

export interface JwtPayload {
  userId: string
  userName: string
  exp?: number
  iat?: number
}

export interface LoginConfig {
  baseUrl: string
  authUrl: string
  tempTokenCheckUrl: string
  jwtTokenCheckUrl: string
  successRedirectUrl: string
  failedRedirectUrl: string
  appId: string
  defaultPort: number
  timeout: number
}

export interface CallbackData {
  tempToken: string
  siteId: string
  quit?: string
}

export interface HttpResponse {
  data: string
  statusCode: number
  headers: Record<string, string>
}

export interface HttpRequestConfig {
  timeout?: number
  headers?: Record<string, string>
  params?: Record<string, string | number>
}

export interface DevEcoSession {
  userId: string
  userName: string
  accessToken: string
  refreshToken: string
  jwtToken: string
  countryCode: string
  language: string
  isRealName: boolean
  createdAt: number
  expiresAt: number
}

export const ACCESS_TOKEN_EXPIRES_MS = 30 * 60 * 1000 // 30 minutes

import HuaweiEndpoints from "../../../huawei-endpoints.json"
import { Runtime } from "@opencode-ai/core/runtime"

/** Base origin of the deveco gateway services, for external callers. */
export const gatewayOrigin: string =
  (HuaweiEndpoints as typeof HuaweiEndpoints & { devecoUsage?: string }).devecoUsage?.trim() || HuaweiEndpoints.devecoStudio

/** `clientType` expected by the credit endpoints: 1 = TUI, 2 = Plugin. */
export function devecoClientType(): 1 | 2 {
  return Runtime.current.analyticsSource.sourceType === "DevEco-Code-Plugin" ? 2 : 1
}

export const DEFAULT_CONFIG: LoginConfig = {
  baseUrl: HuaweiEndpoints.devecoStudio,
  authUrl: "console/DevEcoIDE/apply",
  tempTokenCheckUrl: "authrouter/auth/api/temptoken/check",
  jwtTokenCheckUrl: "authrouter/auth/api/jwToken/check",
  successRedirectUrl: "console/DevEcoCode/loginSuccess",
  failedRedirectUrl: "console/DevEcoCode/loginFailed",
  appId: "1008",
  defaultPort: 10101,
  timeout: 600000, // 10 minutes
}

export const PROVIDER_ID = "deveco"
