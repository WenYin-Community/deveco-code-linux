import crypto from "crypto"
import { exec } from "node:child_process"
import { promisify } from "node:util"
import { logInfo, logWarn, logError } from "./log"
import { LoginCancelledError, NetworkError, UnsupportedRegionError } from "./errors"
import { httpClient } from "./http-client"
import { describeNetworkError } from "./network-error"
import { LocalAuthServer } from "./local-auth-server"
import { tokenStorage } from "./token-storage"
import { saveAuthToDisk } from "./storage"
import { saveCountryRegion } from "./country-region"
import type {
  AccountRegionStatus,
  CallbackData,
  HttpRequestConfig,
  HttpResponse,
  JwtPayload,
  LoginConfig,
  LoginResult,
  TokenCheckResponse,
  UserInfo,
} from "./types"
import { DEFAULT_CONFIG } from "./types"
import { CHINA_ACCOUNT_ONLY_MESSAGE } from "./region-policy"

const execAsync = promisify(exec)
// 登录/登出最多等待打点上传的时间；超过后继续流程，上传留在后台跑。
const ANALYTICS_FLUSH_WAIT_MS = 1000

export interface StartedLogin {
  /** Huawei sign-in page the user must open in a browser. */
  url: string
  /** Settles after the browser callback and token exchange complete. */
  result: Promise<LoginResult>
}

export class LoginService {
  private config: LoginConfig
  private server: LocalAuthServer | null = null
  private userInfo: UserInfo | null = null
  private loginAttempt = 0

  constructor(config?: Partial<LoginConfig>) {
    this.config = { ...DEFAULT_CONFIG, ...config }
  }

  /**
   * Begin a login and return the Huawei sign-in URL immediately, together with
   * a promise that settles when the browser callback arrives.
   *
   * Returning the URL separately is what makes headless servers usable: there
   * is no browser to open locally, so the caller can print/copy the URL for the
   * user to open on their own machine, with the callback port forwarded over
   * SSH. `login()` keeps the all-in-one behavior for existing callers.
   */
  public async startLogin(): Promise<StartedLogin> {
    const attempt = ++this.loginAttempt
    const loginState = this.generateLoginState()
    const server = new LocalAuthServer(
      this.config.defaultPort,
      loginState,
      this.config.baseUrl,
      this.config.successRedirectUrl,
      this.config.failedRedirectUrl,
    )
    await server.start()
    this.server = server

    // Set up the callback promise BEFORE the browser page can be reached so
    // resolveCallback/rejectCallback are ready the instant the server starts
    // receiving requests. If the browser redirects back quickly (e.g. cached
    // OAuth session, auto-approve), the callback must not arrive before the
    // promise handlers are installed — otherwise ?. silently drops it.
    const callbackPromise = server.waitForCallback(this.config.timeout)
    try {
      const url = this.buildLoginUrl(server.getPort(), loginState)
      this.validateLoginUrl(url)

      // Opening a browser is best-effort: a headless server has none, and the
      // returned URL is the intended sign-in path there. A failure must not
      // abort the callback wait.
      await this.openLoginPage(url).catch((err) => {
        logWarn("could not open login page in a browser; open the URL manually", {
          service: "deveco",
          url: url.replace(/code=[^&]*/g, "code=***"),
          error: err instanceof Error ? err.message : String(err),
        })
      })

      return { url, result: this.finishLogin(server, callbackPromise, attempt) }
    } catch (err) {
      await server.stop().catch(() => {})
      if (this.server === server) this.server = null
      throw err
    }
  }

  public async login(): Promise<LoginResult> {
    try {
      const { result } = await this.startLogin()
      return await result
    } catch (err) {
      return this.toLoginResult(err)
    }
  }

  private async finishLogin(
    server: LocalAuthServer,
    callbackPromise: Promise<CallbackData>,
    attempt: number,
  ): Promise<LoginResult> {
    try {
      const callbackData = await callbackPromise

      const jwtToken = await this.getJwtToken(callbackData.tempToken)

      const userInfo = await this.getUserInfoFromJwt(jwtToken)

      if (attempt !== this.loginAttempt) throw new LoginCancelledError()

      const { clearDevecoModelCache } = await import("../deveco-models")
      await tokenStorage.saveToken(jwtToken)

      if (attempt !== this.loginAttempt) {
        if (await tokenStorage.loadToken() === jwtToken) await tokenStorage.clearToken()
        throw new LoginCancelledError()
      }

      clearDevecoModelCache()

      this.userInfo = userInfo

      await this.persistCountryRegion(userInfo.countryCode)

      logInfo("login succeeded", { service: "deveco" })

      // 登录成功后立刻尝试把积压队列发出去：否则要等下一个 30 秒周期或下一次 hook。
      await this.flushAnalyticsQueue("login")

      return {
        success: true,
        userInfo,
      }
    } catch (err) {
      return this.toLoginResult(err)
    } finally {
      await server.stop().catch(() => {})
      if (this.server === server) this.server = null
    }
  }

  private toLoginResult(err: unknown): LoginResult {
    if (err instanceof LoginCancelledError) {
      logInfo("login cancelled by user", { service: "deveco" })
      return {
        success: false,
        cancelled: true,
        error: err.message,
      }
    }
    if (err instanceof UnsupportedRegionError) {
      logError("login failed: unsupported region", { service: "deveco", error: err.message })
      return {
        success: false,
        unsupportedRegion: true,
        error: CHINA_ACCOUNT_ONLY_MESSAGE,
      }
    }
    const raw = err instanceof Error ? err.message : String(err)
    logError("login failed", { service: "deveco", error: raw })
    return {
      success: false,
      error: raw || "Unknown error",
    }
  }

  /**
   * Write the country/region file shared with DevEco Studio.
   *
   * This is a convenience side effect of a successful login: by this point the token is
   * saved and userInfo is set, so a failure here is logged and never turns a successful
   * login into a failed one. The value written is the region reported by the auth server;
   * today that is always "CN" because requireChinaAccount() admits CN accounts only, while the
   * writer itself accepts any two-letter code.
   */
  private async persistCountryRegion(countryCode: string): Promise<void> {
    try {
      await saveCountryRegion(countryCode)
    } catch (err) {
      logWarn("failed to write country region file", {
        service: "deveco",
        error: err instanceof Error ? err.message : String(err),
      })
    }
  }

  public cancel(): void {
    this.loginAttempt++
    if (this.server) {
      this.server.cancel()
    }
  }

  public async isLoggedIn(): Promise<boolean> {
    const token = await tokenStorage.loadToken()
    return token !== null
  }

  public getUserInfo(): UserInfo | null {
    return this.userInfo
  }

  public async logout(): Promise<void> {
    // 先尽量把队列发出去（此刻 token 仍有效），再走清理。顺序反了就等于白等一轮。
    await this.flushAnalyticsQueue("logout")
    this.cancel()
    const { resetAgreementCheck } = await import("@/cli/deveco-agreement-sync")
    resetAgreementCheck()
    this.userInfo = null
    // Independent cleanup must finish even if one credential file cannot be written.
    const results = await Promise.allSettled([
      tokenStorage.clearToken(),
      saveAuthToDisk("deveco", null),
      (async () => {
        const { clearDevEcoAccess } = await import("./access")
        clearDevEcoAccess()
      })(),
      (async () => {
        const { clearDevecoModelCache } = await import("../deveco-models")
        clearDevecoModelCache()
      })(),
      (async () => {
        const { disableAnalyticsMagpie } = await import("../analytics-magpie/uploader")
        await disableAnalyticsMagpie()
      })(),
    ])
    const failure = results.find((result) => result.status === "rejected")
    if (failure?.status === "rejected") throw failure.reason
    logInfo("logout succeeded", { service: "deveco" })
  }

  /**
   * 登录态切换前后的一次性 flush：只做 best-effort。
   *
   * 失败（离线、限流、无 token）只写诊断日志——登录/登出本身绝不能因为打点失败而失败，
   * 队列仍留在本地等周期重试。
   */
  private async flushAnalyticsQueue(reason: "login" | "logout"): Promise<void> {
    try {
      const { flushAnalyticsEvents } = await import("../analytics/uploader")
      // 打点不能拖住登录/登出：最多等 1 秒，之后让上传在后台跑完。
      // 队列只在服务端确认后才会删除，提前返回不会丢数据。
      let timer: ReturnType<typeof setTimeout> | undefined
      const outcome = await Promise.race([
        flushAnalyticsEvents(),
        new Promise<null>((resolve) => {
          timer = setTimeout(() => resolve(null), ANALYTICS_FLUSH_WAIT_MS)
          timer.unref?.()
        }),
      ])
      if (timer) clearTimeout(timer)
      if (!outcome) {
        logInfo(`analytics flush still running at ${reason}; continuing`, { service: "deveco" })
        return
      }
      if (!outcome.success)
        logInfo(`analytics flush skipped at ${reason}`, { service: "deveco", error: outcome.error })
    } catch (error) {
      logInfo(`analytics flush failed at ${reason}`, { service: "deveco", error: String(error) })
    }
  }

  // Generates a one-time CSRF nonce (OAuth `state`).
  // Renamed from `generateClientSecret` to avoid confusion with OAuth client credentials.
  private generateLoginState(): string {
    return crypto.randomUUID().replace(/-/g, "")
  }

  private buildLoginUrl(port: number, loginState: string): string {
    // `code` is the OAuth state parameter echoed back on /callback redirect.
    // Value is a CSRF nonce, not an OAuth client_secret — renamed from `clientSecret`.
    return `${this.config.baseUrl}/${this.config.authUrl}?port=${port}&appid=${this.config.appId}&code=${loginState}`
  }

  /**
   * Reject a login URL before it reaches the OS launcher. `new URL` leaves `$`
   * and backticks in place, which stay active in the Windows shell — so both
   * the scheme and the character set are explicitly allowlisted.
   */
  private validateLoginUrl(loginUrl: string): void {
    const safeUrl = loginUrl.replace(/code=[^&]*/g, "code=***")
    let parsed: URL
    try {
      parsed = new URL(loginUrl)
    } catch (err) {
      logError("invalid login URL", { service: "deveco", url: safeUrl })
      throw new Error("Invalid login URL", { cause: err })
    }
    if (parsed.protocol !== "https:" && parsed.protocol !== "http:") {
      logError("unsupported login URL scheme", { service: "deveco", scheme: parsed.protocol, url: safeUrl })
      throw new Error(`Unsupported login URL scheme: ${parsed.protocol}`)
    }
    if (!/^[A-Za-z0-9._~:/?=&%#@+-]+$/.test(parsed.href)) {
      logError("login URL contains disallowed characters", { service: "deveco", url: safeUrl })
      throw new Error("Login URL contains disallowed characters")
    }
  }

  private async openLoginPage(loginUrl: string): Promise<void> {
    // The allowlist in validateLoginUrl neutralizes shell metacharacters, so
    // wrapping the URL in double quotes is sufficient. Use `cmd start` / `open` /
    // `xdg-open` rather than the `open` npm package, which spawns PowerShell and
    // is blocked by EDR / AppLocker on hardened machines (regression from #531).
    const command =
      process.platform === "win32"
        ? `start "" "${loginUrl}"`
        : process.platform === "darwin"
          ? `open "${loginUrl}"`
          : `xdg-open "${loginUrl}"`

    await execAsync(command)
  }

  /**
   * Auth-server request that turns transport failures into an actionable message.
   * The raw error stays in the log and in `cause`.
   */
  private async requestAuth(url: string, config?: HttpRequestConfig): Promise<HttpResponse> {
    try {
      return await httpClient.get(url, config)
    } catch (err) {
      const hint = describeNetworkError(err, url)
      logError("auth request failed", {
        service: "deveco",
        url,
        error: err instanceof Error ? err.message : String(err),
        ...(hint ? { hint } : {}),
      })
      throw hint ? new NetworkError(hint, { cause: err }) : err
    }
  }

  private async getJwtToken(tempToken: string): Promise<string> {
    const actualTempToken = tempToken.split("&")[0]

    const params = {
      tempToken: actualTempToken,
      site: "CN",
      version: "1.0.0",
      appid: this.config.appId,
    }

    const url = `${this.config.baseUrl}/${this.config.tempTokenCheckUrl}`
    const response = await this.requestAuth(url, { params })

    if (response.statusCode !== 200) {
      logError("failed to get jwtToken", { service: "deveco", statusCode: response.statusCode })
      throw new Error(`Failed to get jwtToken: ${response.statusCode}`)
    }

    const jwtToken = response.data.trim()

    if (jwtToken.split(".").length !== 3) {
      logError("invalid jwtToken format received", { service: "deveco", tokenLength: jwtToken.length })
      throw new Error(`Invalid jwtToken format`)
    }

    return jwtToken
  }

  private async getUserInfoFromJwt(jwtToken: string): Promise<UserInfo> {
    const tokenInfo = await this.checkJwtToken(jwtToken)

    if (!tokenInfo.status || !tokenInfo.userInfo || !tokenInfo.userInfo.accessToken) {
      logError("invalid jwtToken: missing userInfo or accessToken", { service: "deveco", status: tokenInfo.status })
      throw new Error("Invalid jwtToken: missing userInfo")
    }

    this.requireChinaAccount(tokenInfo)

    const JwtPayload = this.parseJwt(jwtToken)

    const userInfo: UserInfo = {
      userId: JwtPayload.userId,
      userName: JwtPayload.userName,
      accessToken: tokenInfo.userInfo.accessToken,
      refreshToken: tokenInfo.userInfo.refreshToken ?? "",
      jwtToken: jwtToken,
      countryCode: tokenInfo.userInfo.nationalCode.trim().toUpperCase(),
      language: "zh_CN",
      isRealName: String(tokenInfo.userInfo.realName) === "true",
    }

    return userInfo
  }

  async checkJwtToken(jwtToken: string, refresh = false): Promise<TokenCheckResponse> {
    const headers = {
      refresh: refresh ? "true" : "false",
      jwtToken: jwtToken,
    }

    const url = `${this.config.baseUrl}/${this.config.jwtTokenCheckUrl}`
    const response = await this.requestAuth(url, { headers })

    if (response.statusCode !== 200) {
      logError("failed to check jwtToken", { service: "deveco", statusCode: response.statusCode })
      throw new Error(`Failed to check jwtToken: ${response.statusCode}`)
    }

    try {
      return httpClient.parseJson(response)
    } catch (err) {
      throw new Error(
        `Invalid response from auth server during token check: ${err instanceof Error ? err.message : String(err)}`,
      )
    }
  }

  /**
   * Country/region code reported by the auth server for an existing token.
   *
   * `checkAccountRegion` only answers supported/unsupported; the backfill needs the code
   * itself. Returns null when the server reported no code, and throws when the request fails
   * so the caller decides whether that is worth logging.
   */
  public async fetchNationalCode(jwtToken: string): Promise<string | null> {
    const tokenInfo = await this.checkJwtToken(jwtToken)
    // A 200 with status false means the token was rejected, so the payload must not be used;
    // the other callers of checkJwtToken guard on the same flag.
    if (!tokenInfo.status) return null
    const code = tokenInfo.userInfo?.nationalCode?.trim().toUpperCase()
    return code ? code : null
  }

  public async checkAccountRegion(jwtToken: string): Promise<AccountRegionStatus> {
    const tokenInfo = await this.checkJwtToken(jwtToken).catch(() => null)
    if (!tokenInfo?.status || !tokenInfo.userInfo) return "unverified"
    return tokenInfo.userInfo.nationalCode?.trim().toUpperCase() === "CN" ? "supported" : "unsupported"
  }

  public parseJwt(token: string): JwtPayload {
    const parts = token.split(".")
    if (parts.length !== 3) {
      throw new Error(`Invalid jwtToken format`)
    }

    const payload = parts[1]
    const base64Url = payload.replace(/-/g, "+").replace(/_/g, "/")
    const base64 = base64Url.padEnd(base64Url.length + ((4 - (base64Url.length % 4)) % 4), "=")
    const json = Buffer.from(base64, "base64").toString("utf8")

    const parsed = JSON.parse(json)
    return {
      userId: parsed.userId ?? "",
      userName: parsed.userName ?? "",
      exp: parsed.exp,
      iat: parsed.iat,
    }
  }

  /**
   * 刷新 accessToken
   * @param jwtToken 当前的 jwtToken
   * @returns 新的 accessToken 和 refreshToken，如果失败返回 null
   */
  async refreshToken(
    jwtToken: string,
  ): Promise<{ accessToken: string; refreshToken: string; isRealName: boolean } | null> {
    const url = `${this.config.baseUrl}/${this.config.jwtTokenCheckUrl}`
    try {
      const headers: Record<string, string> = {
        refresh: "true",
        jwtToken: jwtToken,
      }

      const response = await this.requestAuth(url, { headers })

      if (response.statusCode !== 200) {
        logError(`refreshToken failed: HTTP ${response.statusCode}`, { service: "deveco", url })
        return null
      }

      const result = httpClient.parseJson(response)
      if (!result.status || !result.userInfo || !result.userInfo.accessToken) {
        logError(`refreshToken failed: invalid response`, {
          service: "deveco",
          status: result.status,
          hasUserInfo: !!result.userInfo,
          url,
        })
        return null
      }

      this.requireChinaAccount(result)

      return {
        accessToken: result.userInfo.accessToken,
        refreshToken: result.userInfo.refreshToken ?? "",
        isRealName: String(result.userInfo.realName) === "true",
      }
    } catch (err) {
      if (err instanceof UnsupportedRegionError) throw err
      logError(`refreshToken error: ${err}`, { service: "deveco", url })
      return null
    }
  }

  /**
   * Reconstruct userInfo from a refresh response and the existing JWT.
   * Used on cold start when no userInfo is in memory but a token refresh succeeded.
   */
  setUserInfoFromTokens(
    tokens: { accessToken: string; refreshToken: string; isRealName: boolean },
    jwtToken: string,
  ): void {
    const parsed = this.parseJwt(jwtToken)
    this.userInfo = {
      userId: parsed.userId,
      userName: parsed.userName ?? "",
      accessToken: tokens.accessToken,
      refreshToken: tokens.refreshToken,
      jwtToken,
      countryCode: "",
      language: "",
      isRealName: tokens.isRealName,
    }
  }

  /**
   * Check real-name verification status and return fresh tokens from the API response.
   * @throws when the network request fails, the server returns a non-200 response, or the response is incomplete
   */
  async checkRealNameWithToken(
    jwtToken: string,
  ): Promise<{ verified: boolean; accessToken: string; refreshToken: string }> {
    // Use refresh=true so the server re-queries the account service for the
    // latest real-name status. With refresh=false the server returns the
    // userInfo cached at JWT issuance time, which still shows realName=false
    // even after the user completes real-name authentication in the browser.
    const tokenInfo = await this.checkJwtToken(jwtToken, true)
    if (!tokenInfo?.status || !tokenInfo.userInfo || !tokenInfo.userInfo.accessToken) {
      throw new Error("Server returned an incomplete response. Please try again later.")
    }
    this.requireChinaAccount(tokenInfo)
    return {
      verified: String(tokenInfo.userInfo.realName) === "true",
      accessToken: tokenInfo.userInfo.accessToken,
      refreshToken: tokenInfo.userInfo.refreshToken ?? "",
    }
  }

  private requireChinaAccount(tokenInfo: TokenCheckResponse): void {
    if (tokenInfo.userInfo?.nationalCode?.trim().toUpperCase() === "CN") return
    logError("unsupported account region", {
      service: "deveco",
      nationalCode: tokenInfo.userInfo?.nationalCode ?? "",
    })
    throw new UnsupportedRegionError("Unsupported account region")
  }
}

export const loginService = new LoginService()
