import { expect, test } from "bun:test"
import { Effect } from "effect"
import { LLMRequestPrep } from "@/session/llm/request"
import { SIDE_CHAT_SYSTEM_NOTE } from "@/session/side-chat"

const sessionID = "ses_side_chat_request"

function prepare(system: string[], userSystem = "current explicit system") {
  return LLMRequestPrep.prepare({
    user: {
      id: "msg_user",
      sessionID,
      role: "user",
      time: { created: 1 },
      agent: "test",
      model: { providerID: "azure", modelID: "gpt-5.4", variant: "default" },
      system: userSystem,
    } as any,
    sessionID,
    model: {
      id: "gpt-5.4",
      providerID: "azure",
      api: {
        id: "gpt-5.4",
        url: "https://azure.example",
        npm: "@ai-sdk/azure",
      },
      capabilities: {},
      limit: { context: 128_000, input: 128_000, output: 16_000 },
      options: {},
      variants: {},
    } as any,
    agent: {
      name: "test",
      mode: "primary",
      options: {},
      permission: [],
    } as any,
    system,
    messages: [{ role: "user", content: "hello" }],
    tools: {},
    provider: { id: "azure", options: {} } as any,
    auth: undefined,
    plugin: {
      trigger: (_name: string, _input: unknown, output: unknown) => Effect.succeed(output),
      list: () => Effect.succeed([]),
      init: () => Effect.void,
    } as any,
    flags: { outputTokenMax: 32_000, client: "test" } as any,
    isWorkflow: false,
  })
}

test("side-chat requests keep current user.system", async () => {
  const prepared = await Effect.runPromise(prepare(["current runtime system", SIDE_CHAT_SYSTEM_NOTE]))
  const system = prepared.system.join("\n")

  expect(system).toContain("current runtime system")
  expect(system).toContain("current explicit system")
  expect(system.split(SIDE_CHAT_SYSTEM_NOTE)).toHaveLength(2)
})

test("side-chat requests remove a persisted legacy side-chat note", async () => {
  const prepared = await Effect.runPromise(
    prepare(["current runtime system", SIDE_CHAT_SYSTEM_NOTE], SIDE_CHAT_SYSTEM_NOTE),
  )

  expect(prepared.system.join("\n").split(SIDE_CHAT_SYSTEM_NOTE)).toHaveLength(2)
})

test("main-chat requests retain persisted user.system", async () => {
  const prepared = await Effect.runPromise(prepare(["current runtime system"]))

  expect(prepared.system.join("\n")).toContain("current explicit system")
})
