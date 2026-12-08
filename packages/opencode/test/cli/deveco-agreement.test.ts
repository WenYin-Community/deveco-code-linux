import { describe, expect, test, beforeAll, afterAll, spyOn } from "bun:test"
import http from "http"

let refreshTokenCalls = 0

const tokenRefresh = await import("@/plugin/deveco/token-refresh")
const ensureValidTokenSpy = spyOn(tokenRefresh, "ensureValidToken").mockImplementation(async () => {
  refreshTokenCalls++
  return "new-refreshed-token"
})

const { agreementService, AgreementStatus } = await import("../../src/cli/deveco-agreement")

afterAll(() => {
  ensureValidTokenSpy.mockRestore()
})

describe("agreement session timeout retry", () => {
  let server: http.Server
  let serverUrl: string
  let requestLog: Array<{ body: string; accessToken: string }>

  beforeAll(async () => {
    requestLog = []
    refreshTokenCalls = 0

    server = http.createServer((req, res) => {
      let data = ""
      req.on("data", (chunk: Buffer) => { data += chunk.toString() })
      req.on("end", () => {
        requestLog.push({ body: data, accessToken: "" })

        if (requestLog.length === 1) {
          res.writeHead(200, { "Content-Type": "application/json" })
          res.end(JSON.stringify({ error: "session timeout" }))
        } else {
          res.writeHead(200, { "Content-Type": "application/json" })
          res.end(JSON.stringify({
            errorCode: 0,
            signInfo: [
              {
                isAgree: true,
                version: 2,
                agrType: "20000222",
                country: "CN",
                language: "zh_CN",
                newestVersion: 2,
                newestSubVersion: 0,
                needSign: false,
                matchedVersion: 2,
                matchedSubVersion: 0,
                subVersion: 0,
              },
              {
                isAgree: true,
                version: 2,
                agrType: "10000351",
                country: "CN",
                language: "zh_CN",
                newestVersion: 2,
                newestSubVersion: 0,
                needSign: false,
                matchedVersion: 2,
                matchedSubVersion: 0,
                subVersion: 0,
              },
            ],
          }))
        }
      })
    })

    await new Promise<void>((resolve) => {
      server.listen(0, "127.0.0.1", () => {
        const addr = server.address()
        if (addr && typeof addr === "object") {
          serverUrl = `http://127.0.0.1:${addr.port}/agreementservice/user`
        }
        resolve()
      })
    })
  })

  afterAll(() => {
    server.close()
  })

  test("delegates refreshed token persistence after session timeout", async () => {
    agreementService.configure({ tms_url: serverUrl })

    const kvStore = { get: () => false }
    const result = await agreementService.checkAllAgreements("old-expired-token", "test-user", kvStore)

    expect(requestLog.length).toBe(2)

    expect(refreshTokenCalls).toBe(1)

    expect(ensureValidTokenSpy).toHaveBeenCalledWith({ expectedAccess: "old-expired-token" })

    expect(result.overallStatus).toBe(AgreementStatus.COMPLIANT)
    expect(result.canEnter).toBe(true)
  })

  test("returns SESSION_EXPIRED when token refresh fails", async () => {
    requestLog = []
    refreshTokenCalls = 0

    ensureValidTokenSpy.mockResolvedValueOnce(null)

    const result = await agreementService.checkAllAgreements("expired-token", "test-user", { get: () => false })

    expect(result.canEnter).toBe(false)
    expect(result.overallStatus).toBe(AgreementStatus.SESSION_EXPIRED)
  })
})

describe("agreement offline degradation", () => {
  const testUserId = "test-user-123"

  test("NETWORK_ERROR with local cache allows entry", async () => {
    // Use an unreachable URL to simulate network error
    agreementService.configure({ tms_url: "http://127.0.0.1:1/agreementservice/user" })

    const kvStore = { get: (key: string, defaultValue: unknown) => {
      if (key === `deveco_code_privacy_accepted_${testUserId}`) return true
      return defaultValue
    }}
    const result = await agreementService.checkAllAgreements("test-token", testUserId, kvStore)

    expect(result.overallStatus).toBe(AgreementStatus.NETWORK_ERROR)
    expect(result.canEnter).toBe(true)
    expect(result.hasLocalCache).toBe(true)
  })

  test("NETWORK_ERROR without local cache blocks entry", async () => {
    agreementService.configure({ tms_url: "http://127.0.0.1:1/agreementservice/user" })

    const kvStore = { get: () => false }
    const result = await agreementService.checkAllAgreements("test-token", testUserId, kvStore)

    expect(result.overallStatus).toBe(AgreementStatus.NETWORK_ERROR)
    expect(result.canEnter).toBe(false)
    expect(result.hasLocalCache).toBe(false)
  })

  test("NETWORK_ERROR with other user's cache does not allow entry", async () => {
    agreementService.configure({ tms_url: "http://127.0.0.1:1/agreementservice/user" })

    // User A has cache, but we're checking for User B
    const kvStore = { get: (key: string, defaultValue: unknown) => {
      if (key === "deveco_code_privacy_accepted_user-A") return true
      return defaultValue
    }}
    const result = await agreementService.checkAllAgreements("test-token", "user-B", kvStore)

    expect(result.overallStatus).toBe(AgreementStatus.NETWORK_ERROR)
    expect(result.canEnter).toBe(false)
    expect(result.hasLocalCache).toBe(false)
  })

  test("retryPendingSign succeeds and clears pending flag", async () => {
    let signServer: http.Server
    let signServerUrl = ""

    signServer = http.createServer((_req, res) => {
      res.writeHead(200, { "Content-Type": "application/json" })
      res.end(JSON.stringify({ errorCode: 0 }))
    })

    await new Promise<void>((resolve) => {
      signServer.listen(0, "127.0.0.1", () => {
        const addr = signServer.address()
        if (addr && typeof addr === "object") {
          signServerUrl = `http://127.0.0.1:${addr.port}/agreementservice/user`
        }
        resolve()
      })
    })

    agreementService.configure({ tms_url: signServerUrl })

    const pendingKey = `deveco_code_sign_pending_${testUserId}`
    const kvData: Record<string, unknown> = { [pendingKey]: true }
    const kvStore = {
      get: (key: string, defaultValue: unknown) => kvData[key] ?? defaultValue,
      set: (key: string, value: unknown) => { kvData[key] = value },
    }

    await agreementService.retryPendingSign("test-token", testUserId, kvStore)

    expect(kvData[pendingKey]).toBe(false)

    signServer.close()
  })

  test("retryPendingSign skips when no pending flag", async () => {
    let signCalled = false
    let signServer: http.Server

    signServer = http.createServer((_req, res) => {
      signCalled = true
      res.writeHead(200, { "Content-Type": "application/json" })
      res.end(JSON.stringify({ errorCode: 0 }))
    })

    let signServerUrl = ""
    await new Promise<void>((resolve) => {
      signServer.listen(0, "127.0.0.1", () => {
        const addr = signServer.address()
        if (addr && typeof addr === "object") {
          signServerUrl = `http://127.0.0.1:${addr.port}/agreementservice/user`
        }
        resolve()
      })
    })

    agreementService.configure({ tms_url: signServerUrl })

    const pendingKey = `deveco_code_sign_pending_${testUserId}`
    const kvData: Record<string, unknown> = { [pendingKey]: false }
    const kvStore = {
      get: (key: string, defaultValue: unknown) => kvData[key] ?? defaultValue,
      set: (key: string, value: unknown) => { kvData[key] = value },
    }

    await agreementService.retryPendingSign("test-token", testUserId, kvStore)

    expect(signCalled).toBe(false)

    signServer.close()
  })

  test("retryPendingSign keeps pending flag on failure", async () => {
    agreementService.configure({ tms_url: "http://127.0.0.1:1/agreementservice/user" })

    const pendingKey = `deveco_code_sign_pending_${testUserId}`
    const kvData: Record<string, unknown> = { [pendingKey]: true }
    const kvStore = {
      get: (key: string, defaultValue: unknown) => kvData[key] ?? defaultValue,
      set: (key: string, value: unknown) => { kvData[key] = value },
    }

    await agreementService.retryPendingSign("test-token", testUserId, kvStore)

    expect(kvData[pendingKey]).toBe(true)
  })
})

describe("agreement identity and version coverage", () => {
  test("checks both agreement identities and detects subversion updates", async () => {
    const { AgreementService } = await import("@/cli/deveco-agreement")
    let entries: Array<Record<string, unknown>> = [{ agrType: "20000222", isAgree: true, version: 1, newestVersion: 1 }]
    const server = Bun.serve({
      port: 0,
      fetch: () => Response.json({ errorCode: 0, signInfo: entries }),
    })
    try {
      const service = new AgreementService({ tms_url: server.url.toString() })
      expect((await service.queryAgreement("test-access")).status).toBe(AgreementStatus.NEED_SIGN)
      entries = [...entries, { agrType: "10000351", isAgree: true, version: 1, newestVersion: 1, subVersion: 0, newestSubVersion: 1 }]
      const result = await service.queryAgreement("test-access")
      expect(result.status).toBe(AgreementStatus.NEED_RE_SIGN)
      expect(result.signInfos).toHaveLength(2)
    } finally {
      server.stop(true)
    }
  })
})
