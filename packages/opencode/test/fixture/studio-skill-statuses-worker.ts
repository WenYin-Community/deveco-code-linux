// Child process for skill/studio-project-skills.test.ts: boots a real
// instance in deveco-studio mode and dumps the discovered Skill statuses.
// Runtime.current is resolved from the environment at import time, so studio
// mode cannot be simulated in-process (pattern from mcp/config-writer.test.ts
// and project/instance-bootstrap.test.ts).
import { Effect } from "effect"
import { InstanceStore } from "../../src/project/instance-store"
import { AppRuntime } from "../../src/effect/app-runtime"
import { Skill } from "../../src/skill"

const directory = process.argv[2]
const output = process.argv[3]

if (!directory || !output) {
  throw new Error("usage: studio-skill-statuses-worker.ts <directory> <output>")
}

const statuses = await AppRuntime.runPromise(
  InstanceStore.Service.use((store) =>
    store.provide({ directory }, Effect.gen(function* () {
      const skill = yield* Skill.Service
      return yield* skill.statuses()
    })),
  ),
)
// Results go to a file: plugin and bootstrap logs share stdout.
await Bun.write(
  output,
  JSON.stringify(statuses.map((item) => ({ name: item.name, scope: item.scope, location: item.location }))),
)

process.exit(0)
