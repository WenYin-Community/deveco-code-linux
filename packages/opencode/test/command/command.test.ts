import { afterEach, expect } from "bun:test"
import { Effect } from "effect"
import { Command } from "../../src/command"
import { disposeAllInstances } from "../fixture/fixture"
import { testEffect } from "../lib/effect"

const it = testEffect(Command.defaultLayer)

afterEach(async () => {
  await disposeAllInstances()
})

it.instance("registers explore and general as dispatch commands", () =>
  Effect.gen(function* () {
    const commands = yield* Command.Service.use((service) => service.list())
    const explore = commands.find((command) => command.name === "explore")
    const general = commands.find((command) => command.name === "general")

    expect(explore).toMatchObject({
      name: "explore",
      agent: "explore",
      dispatch: true,
      subtask: false,
      template: "$ARGUMENTS",
    })
    expect(general).toMatchObject({
      name: "general",
      agent: "general",
      dispatch: true,
      subtask: false,
      template: "$ARGUMENTS",
    })
  }),
)
