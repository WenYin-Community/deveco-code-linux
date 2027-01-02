import { HdcPermissionPort } from "@opencode-ai/core/hdc"
import { PermissionV1 } from "@opencode-ai/core/v1/permission"
import { expect, test } from "bun:test"
import { Effect, Layer, Logger } from "effect"
import { EventV2Bridge } from "../../src/event-v2-bridge"
import { HdcPermissionPortV1Layer } from "../../src/hdc/hdc-permission-port"
import { Permission } from "../../src/permission"
import { TestConfig } from "../fixture/config"

test("hdc permission logs omit the raw permission resource", async () => {
  const serial = "FMR0223C13000649"
  const records: Array<{ message: unknown; annotations: Record<string, unknown> }> = []
  const logger = Logger.make((options) => {
    const message = Array.isArray(options.message) ? options.message : [options.message]
    records.push({
      message: message[0],
      annotations: (message[1] ?? {}) as Record<string, unknown>,
    })
  })
  const events = Layer.mock(EventV2Bridge.Service, {
    listen: () => Effect.succeed(Effect.void),
  })
  const permission = Layer.succeed(
    Permission.Service,
    Permission.Service.of({
      ask: () => Effect.fail(new PermissionV1.DeniedError({ ruleset: [] })),
      reply: () => Effect.fail(new PermissionV1.NotFoundError({ requestID: PermissionV1.ID.ascending() })),
      list: () => Effect.succeed([]),
    }),
  )
  const config = TestConfig.layer({
    get: () => Effect.succeed({ permission: { "hdc:shell": "allow" } } as never),
  })
  const layer = HdcPermissionPortV1Layer.pipe(Layer.provide(events), Layer.provide(permission), Layer.provide(config))

  await Effect.gen(function* () {
    const port = yield* HdcPermissionPort
    yield* port.evaluate({
      requestId: "req_log_redaction",
      sessionID: "session_log_redaction",
      action: "hdc:shell",
      resource: `device:${serial}/cmd:ls`,
      productDefault: "ask",
      productCeiling: "ask",
      operationType: "shell ls",
      targetAppOrPath: "N/A",
      targetDevice: "FM***49",
      risk: "execute device command",
      reason: "shell",
      command: `hdc -t ${serial} shell ls`,
      canAlwaysAllow: true,
    })
  }).pipe(Effect.provide(layer), Effect.provide(Logger.layer([logger])), Effect.runPromise)

  expect(records).toHaveLength(1)
  expect(records[0].message).toBe("hdc_permission_evaluated")
  expect(records[0].annotations.pattern).toBeUndefined()
  expect(records[0].annotations.targetDevice).toBeUndefined()
  expect(records[0].annotations.action).toBe("hdc:shell")
  expect(JSON.stringify(records)).not.toContain(serial)
})
