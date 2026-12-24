import { afterAll, afterEach, beforeEach, describe, expect, spyOn, test } from "bun:test"
import { Effect, Layer } from "effect"
import path from "node:path"
import { Session } from "@/session/session"
import { Agent } from "@/agent/agent"
import { Truncate } from "@/tool/truncate"
import { MessageID, SessionID } from "@/session/schema"
import { DEVECO_API_URL } from "@/plugin/deveco-models"
import { resolveChatCompletionEndpoint } from "@/tool/design-tools/utils"
import { UxTruncationCheckTool } from "@/tool/ux-truncation-check/ux-truncation-check-tool"
import { clearSessionCwd, setSessionCwd } from "@/tool/lib/session-cwd"
import { tmpdir } from "../fixture/fixture"

const access = await import("@/plugin/deveco/access")
const check = spyOn(access, "requireDevEcoAccess")
const fetchSpy = spyOn(globalThis, "fetch")

const layer = Layer.mergeAll(
  Layer.mock(Session.Service)({}),
  Layer.mock(Agent.Service)({
    get: () => Effect.succeed({ name: "build", mode: "primary", permission: [], options: {} }),
  }),
  Layer.mock(Truncate.Service)({ output: (content) => Effect.succeed({ content, truncated: false }) }),
)

const ctx = {
  sessionID: SessionID.make("ses_uxac"),
  messageID: MessageID.make("msg_uxac"),
  agent: "build",
  abort: new AbortController().signal,
  messages: [],
  ask: () => Effect.void,
  metadata: () => Effect.void,
}

const GATEWAY_URL = resolveChatCompletionEndpoint(`${DEVECO_API_URL}/no-stream`)

beforeEach(() => {
  check.mockReset().mockResolvedValue("test-access-token")
  fetchSpy.mockReset()
})

afterEach(() => {
  clearSessionCwd(ctx.sessionID)
})

afterAll(() => {
  check.mockRestore()
  fetchSpy.mockRestore()
})

async function writeImage(name = "shot.png") {
  const tmp = await tmpdir()
  const bytes = new Uint8Array([137, 80, 78, 71])
  await Bun.write(path.join(tmp.path, name), bytes)
  setSessionCwd(ctx.sessionID, tmp.path)
  return { bytes, dir: tmp.path }
}

async function execute(args: Record<string, unknown>) {
  return Effect.runPromise(
    Effect.gen(function* () {
      const info = yield* UxTruncationCheckTool
      const tool = yield* info.init()
      return yield* tool.execute(args, ctx)
    }).pipe(Effect.provide(layer)),
  )
}

function okResponse(body: unknown) {
  return new Response(JSON.stringify(body), { status: 200, headers: { "content-type": "application/json" } })
}

describe("ux_truncation_check tool", () => {
  test("description defaults to the truncation-detection text", async () => {
    const description = await Effect.runPromise(
      Effect.gen(function* () {
        const info = yield* UxTruncationCheckTool
        return (yield* info.init()).description
      }).pipe(Effect.provide(layer)),
    )
    expect(description).toContain("截断检测")
  })

  test("description can be injected externally via environment variable", async () => {
    Bun.env["DEVECO_UX_TRUNCATION_CHECK_DESCRIPTION"] = "外部注入的工具描述"
    try {
      const description = await Effect.runPromise(
        Effect.gen(function* () {
          const info = yield* UxTruncationCheckTool
          return (yield* info.init()).description
        }).pipe(Effect.provide(layer)),
      )
      expect(description).toBe("外部注入的工具描述")
    } finally {
      delete Bun.env["DEVECO_UX_TRUNCATION_CHECK_DESCRIPTION"]
    }
  })

  test("list returns the built-in catalog without auth or network", async () => {
    const result = await execute({ list: true })
    const parsed = JSON.parse(result.output)
    expect(parsed.defaultModel).toBe("builtin-truncation")
    expect(parsed.models.map((m: { id: string }) => m.id)).toEqual(["builtin-truncation"])
    expect(parsed.models.find((m: { id: string }) => m.id === "builtin-truncation").default).toBe(true)
    expect(check).not.toHaveBeenCalled()
    expect(fetchSpy).not.toHaveBeenCalled()
  })

  test("check passes the devEco access chain without calling the model", async () => {
    const result = await execute({ check: true })
    expect(result.output).toContain("本地校验通过")
    expect(result.output).toContain("builtin-truncation")
    expect(check).toHaveBeenCalled()
    expect(fetchSpy).not.toHaveBeenCalled()
  })

  test("check reports guidance when access is denied", async () => {
    check.mockReset().mockRejectedValue(new Error("Sign in with your account to use built-in models."))
    const result = await execute({ check: true })
    expect(result.output).toContain("未通过 DevEco Code 账号校验")
    expect(result.output).toContain("Sign in with your account")
    expect(fetchSpy).not.toHaveBeenCalled()
  })

  test("image sends the built-in truncation prompt plus the image segment", async () => {
    const { bytes } = await writeImage()
    fetchSpy.mockResolvedValue(okResponse({ choices: [{ message: { content: "模型结论" } }] }))

    const result = await execute({ image: "shot.png" })
    expect(result.output).toBe("模型结论")
    expect(result.metadata.model).toBe("ux_trunction_check")

    expect(check).toHaveBeenCalled()
    expect(fetchSpy).toHaveBeenCalledTimes(1)
    const [url, init] = fetchSpy.mock.calls[0] as [string, RequestInit]
    expect(url).toBe(GATEWAY_URL)
    expect(init.method).toBe("POST")
    const headers = init.headers as Record<string, string>
    expect(headers.Authorization).toBe("Bearer test-access-token")
    expect(headers["Session-Id"]).toBe("ses_uxac")
    expect(headers.lang).toBe("en")
    expect(headers["Chat-Id"]).toMatch(/^[0-9a-f]{32}$/)
    const body = JSON.parse(init.body as string)
    expect(body).toEqual({
      model: "ux_trunction_check",
      stream: false,
      temperature: 0,
      messages: [
        {
          role: "user",
          content: [
            { type: "image_url", image_url: { url: `data:image/png;base64,${Buffer.from(bytes).toString("base64")}` } },
            { type: "text", text: expect.stringContaining("你是一名资深的 UX/UI 设计专家") },
          ],
        },
      ],
    })
  })

  test("image defaults to defaultModel and joins segmented content", async () => {
    await writeImage()
    fetchSpy.mockResolvedValue(
      okResponse({ choices: [{ message: { content: [{ type: "text", text: "part-1" }, { type: "text", text: "part-2" }] } }] }),
    )
    const result = await execute({ image: "shot.png" })
    expect(result.output).toBe("part-1\npart-2")
    expect(result.metadata.model).toBe("ux_trunction_check")
  })

  test("output path saves the raw gateway response to a worktree file", async () => {
    const { dir } = await writeImage()
    const responseBody = { choices: [{ message: { content: "结论" } }] }
    fetchSpy.mockResolvedValue(okResponse(responseBody))

    const result = await execute({ image: "shot.png", output: ".opencode/ux-truncation-check/res.json" })
    expect(result.output).toContain("结论")
    expect(result.output).toContain("完整响应已保存")
    expect(result.output).toContain("res.json")
    expect(result.metadata.rawFile).toBeTruthy()

    const saved = await Bun.file(path.join(dir, ".opencode/ux-truncation-check/res.json")).text()
    expect(saved).toBe(JSON.stringify(responseBody))
  })

  test("output path outside the worktree is rejected locally", async () => {
    await writeImage()
    const result = await execute({ image: "shot.png", output: "../escape.json" })
    expect(result.output).toContain("超出 worktree 范围")
    expect(fetchSpy).not.toHaveBeenCalled()
  })

  test("image retries once after a 5xx response", async () => {
    await writeImage()
    fetchSpy
      .mockResolvedValueOnce(new Response("boom", { status: 502 }))
      .mockResolvedValueOnce(okResponse({ choices: [{ message: { content: "ok-after-retry" } }] }))
    const result = await execute({ image: "shot.png" })
    expect(result.output).toBe("ok-after-retry")
    expect(fetchSpy).toHaveBeenCalledTimes(2)
  })

  test("image surfaces server-side 401 without leaking the token", async () => {
    await writeImage()
    fetchSpy.mockResolvedValue(new Response("unauthorized", { status: 401 }))
    const result = await execute({ image: "shot.png" })
    expect(result.output).toContain("服务端校验未通过（HTTP 401）")
    expect(result.output).not.toContain("test-access-token")
  })

  test("image reports guidance instead of calling the gateway when access is denied", async () => {
    await writeImage()
    check.mockReset().mockRejectedValue(new Error("Complete real-name authentication before using built-in models."))
    const result = await execute({ image: "shot.png" })
    expect(result.output).toContain("未通过 DevEco Code 账号校验")
    expect(fetchSpy).not.toHaveBeenCalled()
  })

  test("unknown model lists available entries", async () => {
    const result = await execute({ model: "nope" })
    expect(result.output).toContain('模型 "nope" 不在可用清单中')
    expect(result.output).toContain("builtin-truncation")
    expect(fetchSpy).not.toHaveBeenCalled()
  })

  test("missing image is rejected locally", async () => {
    const result = await execute({})
    expect(result.output).toContain("缺少待检测图片")
    expect(fetchSpy).not.toHaveBeenCalled()
  })

  test("image with a missing file is rejected locally", async () => {
    await writeImage()
    const result = await execute({ image: "missing.png" })
    expect(result.output).toContain("does not exist")
    expect(fetchSpy).not.toHaveBeenCalled()
  })

  describe("extra dirs allowlist (DEVECO_UX_TRUNCATION_CHECK_EXTRA_DIRS)", () => {
    test("absolute image path inside the allowlist is accepted", async () => {
      const { bytes, dir } = await writeImage()
      const outside = await tmpdir()
      const imagePath = path.join(outside.path, "shot.png")
      await Bun.write(imagePath, bytes)
      Bun.env["DEVECO_UX_TRUNCATION_CHECK_EXTRA_DIRS"] = outside.path
      try {
        fetchSpy.mockResolvedValue(okResponse({ choices: [{ message: { content: "allowlist 结论" } }] }))
        const result = await execute({ image: imagePath })
        expect(result.output).toBe("allowlist 结论")
        const body = JSON.parse((fetchSpy.mock.calls[0] as [string, RequestInit])[1].body as string)
        expect(body.messages[0].content).toEqual([
          { type: "image_url", image_url: { url: `data:image/png;base64,${Buffer.from(bytes).toString("base64")}` } },
          { type: "text", text: expect.any(String) },
        ])
      } finally {
        delete Bun.env["DEVECO_UX_TRUNCATION_CHECK_EXTRA_DIRS"]
      }
      expect(dir).toBeTruthy()
    })

    test("absolute image path outside the allowlist is rejected locally", async () => {
      const { bytes } = await writeImage()
      const outside = await tmpdir()
      const imagePath = path.join(outside.path, "shot.png")
      await Bun.write(imagePath, bytes)
      Bun.env["DEVECO_UX_TRUNCATION_CHECK_EXTRA_DIRS"] = "C:/definitely/not/a/real/dir"
      try {
        const result = await execute({ image: imagePath })
        expect(result.output).toContain("must be inside the worktree or the DEVECO_UX_TRUNCATION_CHECK_EXTRA_DIRS allowlist")
        expect(fetchSpy).not.toHaveBeenCalled()
      } finally {
        delete Bun.env["DEVECO_UX_TRUNCATION_CHECK_EXTRA_DIRS"]
      }
    })

    test("absolute image path is still rejected when no allowlist is configured", async () => {
      const { bytes } = await writeImage()
      const outside = await tmpdir()
      const imagePath = path.join(outside.path, "shot.png")
      await Bun.write(imagePath, bytes)
      const result = await execute({ image: imagePath })
      expect(result.output).toContain("图片处理失败")
      expect(result.output).toContain("must be inside the worktree")
      expect(fetchSpy).not.toHaveBeenCalled()
    })

    test("worktree-relative image still works when an allowlist is configured", async () => {
      const { bytes } = await writeImage()
      Bun.env["DEVECO_UX_TRUNCATION_CHECK_EXTRA_DIRS"] = "C:/definitely/not/a/real/dir"
      try {
        fetchSpy.mockResolvedValue(okResponse({ choices: [{ message: { content: "相对路径结论" } }] }))
        const result = await execute({ image: "shot.png" })
        expect(result.output).toBe("相对路径结论")
        const body = JSON.parse((fetchSpy.mock.calls[0] as [string, RequestInit])[1].body as string)
        expect(body.messages[0].content[0].image_url.url).toBe(
          `data:image/png;base64,${Buffer.from(bytes).toString("base64")}`,
        )
      } finally {
        delete Bun.env["DEVECO_UX_TRUNCATION_CHECK_EXTRA_DIRS"]
      }
    })

    test("output path inside the allowlist saves the raw response", async () => {
      const { bytes } = await writeImage()
      const outside = await tmpdir()
      const outputPath = path.join(outside.path, "raw.json")
      const responseBody = { choices: [{ message: { content: "结论" } }] }
      Bun.env["DEVECO_UX_TRUNCATION_CHECK_EXTRA_DIRS"] = outside.path
      try {
        fetchSpy.mockResolvedValue(okResponse(responseBody))
        const result = await execute({ image: "shot.png", output: outputPath })
        expect(result.output).toContain("完整响应已保存")
        const saved = await Bun.file(outputPath).text()
        expect(saved).toBe(JSON.stringify(responseBody))
      } finally {
        delete Bun.env["DEVECO_UX_TRUNCATION_CHECK_EXTRA_DIRS"]
      }
      expect(bytes).toBeTruthy()
    })

    test("output path outside the allowlist is rejected locally", async () => {
      await writeImage()
      const outside = await tmpdir()
      const outputPath = path.join(outside.path, "escape.json")
      const result = await execute({ image: "shot.png", output: outputPath })
      expect(result.output).toContain("超出 worktree")
      expect(fetchSpy).not.toHaveBeenCalled()
    })
  })
})
