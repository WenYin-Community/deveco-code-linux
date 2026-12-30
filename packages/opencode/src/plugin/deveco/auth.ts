import { logInfo, logWarn } from "./log"
import { countryRegionFileIsUsable, saveCountryRegion } from "./country-region"
import { loginService, type StartedLogin } from "./login-service"
import { tokenStorage } from "./token-storage"
import { loadAccessTokenFromDisk, loadIsRealNameFromDisk, saveAuthToDisk } from "./storage"
import type { AccountRegionStatus, DevEcoSession, LoginResult } from "./types"
import { ACCESS_TOKEN_EXPIRES_MS } from "./types"
import { MAINLAND_CHINA_ONLY_MESSAGE, regionPolicy } from "./region-policy"

export class DevEcoAuth {
  async isLoggedIn(): Promise<boolean> {
    return loginService.isLoggedIn()
  }

  async getSession(): Promise<DevEcoSession | null> {
    const jwtToken = await tokenStorage.loadToken()
    if (!jwtToken) return null
    const userInfo = loginService.getUserInfo()
    if (userInfo?.jwtToken === jwtToken) {
      const now = Date.now()
      return {
        ...userInfo,
        createdAt: now,
        expiresAt: now + 30 * 24 * 60 * 60 * 1000,
      }
    }
    if (jwtToken) {
      try {
        const parsed = loginService.parseJwt(jwtToken)
        if (parsed.userId) {
          // When restoring from jwtToken only (no userInfo in memory),
          // accessToken may be stored in auth.json — read it from disk
          const accessToken = loadAccessTokenFromDisk()
          return {
            userId: parsed.userId,
            userName: parsed.userName ?? "",
            accessToken,
            refreshToken: "",
            jwtToken,
            countryCode: "",
            language: "",
            isRealName: loadIsRealNameFromDisk() ?? false,
            ...(() => {
              const now = Date.now()
              return { createdAt: now, expiresAt: now + 30 * 24 * 60 * 60 * 1000 }
            })(),
          }
        }
      } catch (err) {
        // ignore parse errors — session may not be available from disk token
        logWarn("failed to parse jwtToken when restoring session from disk", {
          service: "deveco",
          error: err instanceof Error ? err.message : String(err),
        })
      }
    }
    return null
  }

  async login(): Promise<LoginResult> {
    const region = await regionPolicy.checkAccess()
    if (!region.allowed) {
      return {
        success: false,
        unsupportedRegion: true,
        error: MAINLAND_CHINA_ONLY_MESSAGE,
      }
    }
    return loginService.login()
  }

  /**
   * Start a login and return the sign-in URL immediately, so headless callers
   * can show/copy it while the callback server keeps waiting.
   */
  async startLogin(): Promise<StartedLogin> {
    const region = await regionPolicy.checkAccess()
    if (!region.allowed) throw new Error(MAINLAND_CHINA_ONLY_MESSAGE)
    return loginService.startLogin()
  }

  /**
   * Restore a missing country/region file from the auth server.
   *
   * `login()` writes the file, so users who signed in before the file existed — or who
   * deleted it — would never get it back: `getSession()` rebuilds the session from the JWT,
   * and the JWT carries no country information. One token check yields the code without
   * forcing a re-login.
   *
   * Best effort: the first call owns the attempt (both the file probe and the request are
   * skipped when a file already exists or no token is stored), every failure is logged and
   * swallowed, and the returned promise never rejects
   */
  async syncCountryRegion(): Promise<void> {
    if (this.countryRegionSync) return this.countryRegionSync
    this.countryRegionSync = this.backfillCountryRegion()
    return this.countryRegionSync
  }

  private countryRegionSync: Promise<void> | null = null

  private async backfillCountryRegion(): Promise<void> {
    try {
      await this.restoreCountryRegion()
    } catch (err) {
      logWarn("failed to restore country region file", {
        service: "deveco",
        error: err instanceof Error ? err.message : String(err),
      })
    }
  }

  private async restoreCountryRegion(): Promise<void> {
    if (await countryRegionFileIsUsable()) return

    const jwtToken = await tokenStorage.loadToken()
    if (!jwtToken) return

    if (this.isCountryRegionTokenExpired(jwtToken)) {
      logWarn("country region backfill skipped: JWT token has expired, user needs to re-login", {
        service: "deveco",
      })
      return
    }

    const code = await loginService.fetchNationalCode(jwtToken)
    if (!code) {
      logWarn("auth server reported no country code; country region file not restored", { service: "deveco" })
      return
    }

    // The probe and the request take long enough for a logout or an account switch to land
    // in between; writing now would overwrite the value the newer session just stored.
    if ((await tokenStorage.loadToken()) !== jwtToken) return

    if (await saveCountryRegion(code)) {
      logInfo("restored missing country region file", { service: "deveco", countryCode: code })
    }
  }

  /**
   * An expired token cannot pass the check, and the check reports that as an error, which
   * every startup would repeat. refreshToken() skips the same case for the same reason;
   * an unparsable token is still sent so the server decides.
   */
  private isCountryRegionTokenExpired(jwtToken: string): boolean {
    try {
      const expiresAt = loginService.parseJwt(jwtToken).exp
      if (!expiresAt) return false
      return Date.now() >= expiresAt * 1000
    } catch {
      // JWT parse failure — let the server decide if it is still valid
      return false
    }
  }

  cancel(): void {
    loginService.cancel()
  }

  async logout(): Promise<void> {
    return loginService.logout()
  }

  async checkAccountRegion(): Promise<AccountRegionStatus> {
    const jwtToken = await tokenStorage.loadToken()
    if (!jwtToken) return "unverified"
    return loginService.checkAccountRegion(jwtToken)
  }

  /**
   * 检查 token 是否过期
   * @param expires 过期时间戳（毫秒）
   * @returns true 表示已过期
   */
  isTokenExpired(expires: number): boolean {
    return Date.now() >= expires
  }

  /**
   * 检查存储的 JWT token 是否已过期。
   * 用于启动时快速判断用户凭证是否失效，无需发起网络请求。
   * @returns true 表示 JWT 已过期，false 表示仍有效，null 表示未找到 token 或解析失败
   */
  async isJwtExpired(): Promise<boolean | null> {
    const jwtToken = await tokenStorage.loadToken()
    if (!jwtToken) return null
    try {
      const parsed = loginService.parseJwt(jwtToken)
      if (parsed.exp) return Date.now() >= parsed.exp * 1000
      return null
    } catch {
      return null
    }
  }

  /**
   * 刷新 accessToken
   * @returns 刷新成功返回新的 token 信息，失败返回 null
   */
  async refreshToken(): Promise<{ accessToken: string; refreshToken: string; isRealName: boolean } | null> {
    const userInfo = this.getUserInfo()
    const jwtToken = await tokenStorage.loadToken()
    if (!jwtToken) return null

    // If the JWT token itself has expired, refreshing will always fail — skip the
    // HTTP request and return null so the caller can prompt re-login.
    try {
      const parsed = loginService.parseJwt(jwtToken)
      if (parsed.exp && Date.now() >= parsed.exp * 1000) {
        logWarn("refreshToken skipped: JWT token has expired, user needs to re-login", { service: "deveco" })
        return null
      }
    } catch {
      // JWT parse failure — let the server decide if it's still valid
    }

    const newTokens = await loginService.refreshToken(jwtToken)
    if (!newTokens) return null
    if (await tokenStorage.loadToken() !== jwtToken) return null

    if (userInfo?.jwtToken === jwtToken) {
      userInfo.accessToken = newTokens.accessToken
      userInfo.refreshToken = newTokens.refreshToken
      userInfo.isRealName = newTokens.isRealName
    } else {
      // Cold start: no userInfo in memory — reconstruct from refresh response + JWT
      try {
        loginService.setUserInfoFromTokens(newTokens, jwtToken)
      } catch {
        // JWT parse failure — isRealName still available via loadIsRealNameFromDisk() or checkRealName()
      }
    }

    return newTokens
  }

  /**
   * Check real-name verification status via API.
   * Uses checkRealNameWithToken internally so that refreshed tokens from the
   * server are persisted — refresh=true may rotate tokens on the server, so
   * we must save the new tokens to avoid invalidating the local credentials.
   * Persists the result to auth.json when verified (one-way: false → true).
   * @returns true if verified, false if not, null if no token or check failed
   */
  async checkRealName(): Promise<boolean | null> {
    const expectedAccess = loadAccessTokenFromDisk()
    const jwtToken = await tokenStorage.loadToken()
    if (!jwtToken) return null
    try {
      return await this.checkRealNameForToken(jwtToken, expectedAccess)
    } catch (err) {
      logWarn("checkRealName failed", {
        service: "deveco",
        error: err instanceof Error ? err.message : String(err),
      })
      return null
    }
  }

  private async checkRealNameForToken(jwtToken: string, expectedAccess: string): Promise<boolean | null> {
    const result = await loginService.checkRealNameWithToken(jwtToken)
    if (await tokenStorage.loadToken() !== jwtToken) return null
    if (result.verified) {
      await saveAuthToDisk("deveco", {
        type: "oauth",
        access: result.accessToken,
        refresh: result.refreshToken,
        expires: Date.now() + ACCESS_TOKEN_EXPIRES_MS,
        isRealName: true,
      }, expectedAccess)
    }
    return result.verified
  }

  /**
   * Check real-name verification status via API, returning fresh tokens.
   * @returns verified status plus current tokens, or null if no token is stored locally
   * @throws when the network request fails or the server response is invalid
   */
  async checkRealNameWithToken(): Promise<{ verified: boolean; accessToken: string; refreshToken: string } | null> {
    const jwtToken = await tokenStorage.loadToken()
    if (!jwtToken) return null
    return loginService.checkRealNameWithToken(jwtToken)
  }

  private getUserInfo() {
    return loginService.getUserInfo()
  }

  /**
   * 获取当前登录用户的 userId，供 AgreementService 使用。
   * 优先从内存中的 userInfo 取，其次从持久化的 jwtToken 解析。
   * 解析失败返回 null（不抛出错误）。
   */
  async getUserId(): Promise<string | null> {
    const jwtToken = await tokenStorage.loadToken()
    if (!jwtToken) return null
    const userInfo = this.getUserInfo()
    if (userInfo?.jwtToken === jwtToken && userInfo.userId) return userInfo.userId
    try {
      const parsed = loginService.parseJwt(jwtToken)
      return parsed.userId || null
    } catch (err) {
      logWarn("failed to parse jwtToken for userId", {
        service: "deveco",
        error: err instanceof Error ? err.message : String(err),
      })
      return null
    }
  }
}

export const devecoAuth = new DevEcoAuth()
