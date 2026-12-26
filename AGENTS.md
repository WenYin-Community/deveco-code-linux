- To regenerate the JavaScript SDK, run `./packages/sdk/js/script/build.ts`.
- The default development branch in this repo is `develop`.
- A local `main` ref may not exist; use `develop` or `origin/develop` for diffs.

## Scoped Instructions

- When working in `integrations/intellij-plugin`, read and follow [integrations/intellij-plugin/AGENTS.md](integrations/intellij-plugin/AGENTS.md). Those plugin-specific rules refine the repository-wide rules in this file.

## Branch Names

Use a short branch name of at most three words, separated by hyphens. Do not use slashes or type prefixes such as `feat/` or `fix/`.

Examples: `session-recovery`, `fix-scroll-state`, `regenerate-sdk`.

## Commits and PR Titles

Use conventional commit-style messages and PR titles: `type(scope): summary`.

Valid types are `feat`, `fix`, `docs`, `chore`, `refactor`, and `test`. Scopes are optional; use the affected package or area when helpful, e.g. `core`, `deveco`, `tui`, `app`, `desktop`, `sdk`, or `plugin`.

Examples: `fix(tui): simplify thinking toggle styling`, `docs: update contributing guide`, `chore(sdk): regenerate types`.

### Sign-off

Every commit **must** include a `Signed-off-by` trailer. Read the name and email from git config (`git config user.name`, `git config user.email`). Commit tooling may append AI attribution metadata and AI `Co-authored-by` trailers. Add human `Co-authored-by` trailers only for people who made an actual contribution.

```
Signed-off-by: <git config user.name> <git config user.email>
```

## Commit Granularity

Group changes by feature; do not commit after every small edit. Keep each PR
within 10 commits so the history stays easy to bisect and revert.

## CHANGELOG

This fork maintains `CHANGELOG.md` for its own Linux releases. Update it on
`develop` or a release branch when cutting a release; entries describe the
user-facing changes in that release. Release-specific detail belongs in the
CHANGELOG, while implementation detail can stay in the commit message.

`script/changelog.ts` remains available when a model-backed run is usable, but
it is not required. A hand-written entry is acceptable when the generator is
unavailable.

## Style Guide

### General Principles

- Keep things in one function unless composable or reusable
- Do not extract single-use helpers preemptively. Inline the logic at the call site unless the helper is reused, hides a genuinely complex boundary, or has a clear independent name that improves the caller.
- Avoid `try`/`catch` where possible
- Avoid using the `any` type
- Use Bun APIs when possible, like `Bun.file()`
- Rely on type inference when possible; avoid explicit type annotations or interfaces unless necessary for exports or clarity
- Prefer functional array methods (flatMap, filter, map) over for loops; use type guards on filter to maintain type inference downstream
- In `src/config`, follow the existing self-export pattern at the top of the file (for example `export * as ConfigAgent from "./agent"`) when adding a new config module.

Reduce total variable count by inlining when a value is only used once.

```ts
// Good
const journal = await Bun.file(path.join(dir, "journal.json")).json()

// Bad
const journalPath = path.join(dir, "journal.json")
const journal = await Bun.file(journalPath).json()
```

### Destructuring

Avoid unnecessary destructuring. Use dot notation to preserve context.

```ts
// Good
obj.a
obj.b

// Bad
const { a, b } = obj
```

### Imports

- Never alias imports. Do not use `import { foo as bar } from "..."` or renamed imports like `resolve as pathResolve`.
- Never use star imports. Do not use `import * as Foo from "..."` or `import type * as Foo from "..."`.
- If a namespace-style value is needed, import the module's own exported namespace by name, for example `import { Project } from "@opencode-ai/core/project"`, then reference `Project.ID`.
- Prefer dynamic imports for heavy modules that are only needed in selected code paths, especially in startup-sensitive entrypoints. Destructure dynamic import bindings near the top of the narrowest scope that needs them so they read like normal imports. Avoid inline chains such as `await import("./module").then((mod) => mod.value())` or `(await import("./module")).value()`. Keep branch-specific imports inside the branch that needs them to preserve lazy loading.

### Variables

Prefer `const` over `let`. Use ternaries or early returns instead of reassignment.

```ts
// Good
const foo = condition ? 1 : 2

// Bad
let foo
if (condition) foo = 1
else foo = 2
```

### Control Flow

Avoid `else` statements. Prefer early returns.

```ts
// Good
function foo() {
  if (condition) return 1
  return 2
}

// Bad
function foo() {
  if (condition) return 1
  else return 2
}
```

### Complex Logic

When a function has several validation branches or supporting details, make the main function read as the happy path and move supporting details into small helpers below it.

```ts
// Good
export function loadThing(input: unknown) {
  const config = requireConfig(input)
  const metadata = readMetadata(input)
  return createThing({ config, metadata })
}

function requireConfig(input: unknown) {
  ...
}
```

- Keep helpers close to the code they support, below the main export when that improves readability.
- Do not over-abstract simple expressions into many single-use helpers; extract only when it names a real concept like `requireConfig` or `readMetadata`.
- Do not return `Effect` from helpers unless they actually perform effectful work. Synchronous parsing, validation, and option building should stay synchronous.
- Prefer Effect schema helpers such as `Schema.UnknownFromJsonString` and `Schema.decodeUnknownOption` over manual `JSON.parse` wrapped in `Effect.try` when parsing untrusted JSON strings.
- Add comments for non-obvious constraints and surprising behavior, not for obvious assignments or control flow.

### Schema Definitions (Drizzle)

Use snake_case for field names so column names don't need to be redefined as strings.

```ts
// Good
const table = sqliteTable("session", {
  id: text().primaryKey(),
  project_id: text().notNull(),
  created_at: integer().notNull(),
})

// Bad
const table = sqliteTable("session", {
  id: text("id").primaryKey(),
  projectID: text("project_id").notNull(),
  createdAt: integer("created_at").notNull(),
})
```

## Testing

- Avoid mocks as much as possible
- Test actual implementation, do not duplicate logic into tests
- Tests cannot run from repo root (guard: `do-not-run-tests-from-root`); run from package dirs like `packages/opencode`.

## Type Checking

- Always run `bun typecheck` from package directories (e.g., `packages/opencode`), never `tsc` directly.

## Skills

Skills come in two modes. Decide by intent:

- **Built-in** — host-owned Skills come from `packages/opencode/resources/skills/`
  and are embedded at build time. Harness owns `deveco-cli`,
  `hmos-arkui-develop-skill`, `hmos-dfx-analyzer`, `hmos-one-sdk-skill`, and
  `ui-verification-with-deeplink`; its config hook installs these resources.
- **User** — personal or temporary. Lives in a user directory: global
  `~/.config/deveco/skills/`, or project `.deveco/skills/`.

A skill in the wrong place fails silently at the next upgrade.
`~/.local/share/deveco/skills/` is a runtime artifact — never hand-edit it.

Other locations are also scanned; see
[docs/skill-authoring.md](docs/skill-authoring.md) for the full list and the
authoring convention.

## V2 Session Core

- Keep durable prompt admission separate from model execution. `SessionV2.prompt(...)` admits one durable `session_input` row before scheduling advisory `SessionExecution.wake(sessionID)` unless `resume: false` requests admit-only behavior. The serialized runner promotes admitted inputs into visible user messages at safe boundaries.
- Reusing a Session ID adopts the existing Session. Reusing a prompt message ID reconciles an exact retry only when Session, prompt, and delivery mode match; conflicting reuse fails. Historical projected prompts lazily synthesize promoted inbox records during exact retry.
- Keep `SessionExecution` process-global and Session-ID based. Its local implementation owns the process-local Session coordinator and discovers placement through `SessionStore` plus `LocationServiceMap.get(session.location)` only when a drain starts; no layer should take a Session ID. V2 interruption targets the active process-local ownership chain for that Session; idle or missing interruption is a no-op.
- Keep `SessionRunner`, model resolution, tool registry, permissions, and filesystem Location-scoped. Omitted `Location.workspaceID` means implicit-local placement; explicit workspace identity remains reserved for future placement semantics.
- Preserve one explicit `llm.stream(request)` call per provider turn and reload projected history before durable continuation. Do not bridge through legacy `SessionPrompt.loop(...)` or delegate orchestration to an in-memory tool loop.
- Keep local Session drains process-local until clustering is implemented. `SessionRunCoordinator` joins explicit same-Session resumes, coalesces prompt wakeups, and allows different Sessions to run concurrently. Advisory wakes drain eligible durable inbox rows only; post-crash activity recovery requires a separate explicit design before it may retry provider work.
- Keep delivery vocabulary explicit. Prompts steer by default and coalesce into the active activity at the next safe provider-turn boundary. Explicit `queue` inputs open FIFO future activities one at a time after the active activity settles.
- Keep EventV2 replay owner claims separate from clustered Session execution ownership.
- Keep the System Context algebra, registry, and built-ins in `src/system-context`; keep Context Source producers with their observed domains, and keep Session History selection plus Context Epoch persistence Session-owned.

Harness ships the DFX companion file list in the skill's `FILES.md`. The host reads it through the generic skill loader.

## 构建缓存清理（每次更新项目后必须执行）

每次完成代码更新、依赖变更或构建后，必须清理构建缓存与产物，避免陈旧缓存导致异常。在项目根执行：

```bash
rm -rf .turbo packages/*/.turbo packages/sdk/js/.turbo
rm -rf packages/sdk/js/dist
find . -name '*.tsbuildinfo' -not -path './node_modules/*' -delete
rm -rf node_modules/.cache
```

- 只清理构建产物与缓存（`dist`、`.turbo`、`*.tsbuildinfo`、`node_modules/.cache`），**不要删除** `node_modules` 依赖；如需重装依赖用 `bun install`。
- 清理后按需重新构建或类型检查，以重新生成产物。
