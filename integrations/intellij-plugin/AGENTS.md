# AGENTS.md

IntelliJ Platform plugin written in Kotlin/JVM. It embeds DevEco Code through ACP and
uses the DevEco HTTP sidecar for durable session data. This is not an ArkTS/HarmonyOS
application.

## Environment and packaging

### Environment

- Use JDK 21 and the Bun version pinned by the root `package.json`.
- From the repository root, install Bun dependencies before building the bundled CLI:

```bash
bun install
bun run --cwd packages/opencode postinstall
```

- Run Gradle from `integrations/intellij-plugin`:
  - macOS: `./gradlew <task>`
  - Windows: `.\gradlew.bat <task>`
- Gradle 9.6.1 is pinned. A fresh worktree may need `gradle/wrapper/gradle-wrapper.jar`
  restored before using the wrapper; the publish workflow contains that bootstrap step.
- `runIde -PideSdkPath=<path>` requires a compatible local DevEco Studio SDK/JBR.

### Packaging

`platformTarget` defaults to `261`. `cliTarget` is `darwin-arm64` for macOS Apple
Silicon, `darwin-x64` for macOS Intel, and `win32-x64` for Windows x64.

When packaging, use `DEVECO_CHANNEL=stable` unless another channel is explicitly requested.
Set it explicitly; otherwise the CLI infers its channel from the current Git branch.

```bash
# macOS
DEVECO_CHANNEL=stable ./gradlew buildPlugin -PplatformTarget=261 -PcliTarget=darwin-arm64
```

```powershell
# Windows
$env:DEVECO_CHANNEL = "stable"
.\gradlew.bat buildPlugin -PplatformTarget=261 -PcliTarget=win32-x64
```

### Build constraints

- Kotlin stdlib is not bundled. Preserve the `acp-jvm` exclusions for `kotlin-stdlib`
  and `kotlinx-coroutines-core-jvm`.
- UI uses Compose through Jewel. Keep bundled Jewel modules synchronized between
  `plugin.xml` and `build.gradle.kts`, and preserve the `com.intellij.modules.compose`
  dependency.
- Source is Kotlin under `org.deveco.code`. Add dependencies through
  `gradle/libs.versions.toml`.
- Plugin tests run through Gradle; root-level `bun test` does not cover them.

## Model and architecture

### Runtime boundaries

- `SharedAcpBackend` owns one shared `deveco acp` process, the HTTP sidecar, and routing
  by session ID. `AcpClientService` is the project-level facade.
- ACP is the live transport. Convert protocol values at the ACP boundary before they
  enter domain or UI APIs.

### Session ownership

The long-lived ownership hierarchy is:

```text
SessionController                  session runtime facade
├── ChatSession                    session state aggregate
│   └── ConversationThread
│       └── ConversationActivity
│           ├── ConversationInput
│           └── ConversationItem
└── SessionContext                 collaboration context
    └── references ChatSession, project, ACP, options, and commands
```

- `SessionController` is the runtime entry point and coordinator for one IDE session. It
  drives lifecycle and user operations but must not become a second state store.
- `ChatSession` owns the session state: conversation, draft, view, configuration, status,
  and lifecycle.
- `ConversationThread` owns one main or subagent conversation.
- `ConversationActivity` owns one turn. Session lifecycle is the parent; turn execution
  is the child, and one session may contain zero, one, or many turns.
- `ConversationInput` is committed/admitted turn input.
- `ConversationItem` is the ordered user/assistant/tool/system transcript projection.
- `SessionContext` supplies shared session capabilities to feature components. It
  references `ChatSession` and services but must not own a parallel copy of their state.
- Preserve stable message IDs across optimistic, live, replay, and snapshot state.

Long-lived supporting responsibilities:

- `Prompt` is the committed model-input source of truth.
- `PromptDraft` is editable composer state and is intentionally narrower than `Prompt`.
- `ConversationView` and `SessionViewState` are UI-only state.
- `SessionConfiguration` and `SessionModelStore` own model/mode preferences.
- `SessionSnapshot` reconciles durable backend state with optimistic/local state.
- `SessionStorage` is existing auxiliary persistence, never a second transcript. Do not
  extend it with new persisted data without explicit approval.

Do not add a parallel top-level session, conversation, turn, message, prompt, or view
model. Add a new model only when it has an independent identity, lifecycle, owner,
or multiple consumers.

`ConversationActivity.inputs` and `.items` are separate projections and currently require
explicit synchronization. Do not add a third copy of user text, attachments, or delivery
state.

`ConversationItem.ToolItem.native` is existing ACP coupling debt. Do not deepen it or pass
`SessionUpdate` objects into additional layers.

### Extension rules

Prefer these extension points:

| New content | Extend first |
| --- | --- |
| AI provider/model | `SessionConfiguration`, `ModelChoice`, `SessionModelStore` |
| User input kind | `PromptPart` and its ACP adapter |
| Assistant/tool message kind | `ConversationItem` and its projector |
| Turn behavior/state | `TurnEvent`, `PromptTurn`, `ConversationActivity` |
| Session lifecycle concern | `SessionLifecycle` plus an owner-owned subscription |
| UI-only state | `ConversationView` or `SessionViewState` |
| New local persisted state | Do not add without explicit approval |
| Durable backend field | `SessionSnapshot` projection |
| ACP-specific field | ACP mapper, never a new domain field directly |

- One state has one owner and one source of truth.
- Organize production code around models and functions associated with those models.
  Before adding logic, identify its owning model, file, and lifecycle; do not place it in
  a generic helper or `Utils` bucket. If no existing model owns it, first determine whether
  an existing model can be extended before introducing a new one.
- Derive values when possible; do not persist duplicate state.
- Do not introduce a persistence mechanism in the plugin without explicit approval. New
  persisted state creates upgrade and compatibility requirements.
- Closed variants use sealed hierarchies. Open categories use stable IDs and maps or
  registries.
- If a value is derivable, UI-only, protocol-only, or single-use, do not introduce a shared
  model.

### File size

- New handwritten Kotlin source and test files stay below 1000 lines.
- Treat 700 lines as an early warning and identify the next ownership boundary.
- Unless strictly necessary and fully justified, do not add new functions, models, or
  fields to an existing file above 1000 lines.
- Do not evade the limit by moving code into another oversized file or a large anonymous
  host object.
- Split by owner, lifecycle, or reason to change, not arbitrary line count.
- Generated sources and vendored code are exempt.

## Pre-commit

### Required checks

1. Run `spotlessApply` proactively before committing.
2. Run `check` for compilation and tests.
3. Run `formatCheck` or `spotlessCheck` to verify formatting.
4. Run `verifyPlugin` when changing plugin metadata, dependencies, or platform
   compatibility.

### Documentation

- When package ownership changes, update this file in the same change.

### Comment rules

- Add comments only for necessary non-obvious constraints, invariants, or surprising
  behavior. Keep them accurate and concise; do not add long explanatory comments,
  change-history notes, or log-style comments.
