---
name: customize-deveco
description: "Use ONLY when the user is working in DevEco Studio with the DevEco Code plugin (the IDE tool window / chat panel) and asks about that plugin's own behavior, settings, sessions, models, permissions, skills, MCP, config file locations, or troubleshooting. Covers the plugin's isolated storage under the DevEco Studio system/cache directory, project-scoped config, and IDE-only features. Do not use for the user's own application code."
---

# Customizing DevEco Code in DevEco Studio

This skill version ships only in the DevEco Studio plugin build. The terminal
CLI/TUI build ships a different version of `customize-deveco` with CLI paths; do
not apply the plugin paths below in a terminal, and do not apply CLI paths here.

## What the plugin runs

- The plugin bundles its own DevEco Code CLI. There is no PATH or environment
  fallback to another binary.
- One shared `deveco acp` backend process serves every open IDE project, plus a
  loopback HTTP API for session, config, skill, and MCP operations. Sessions are
  routed by session ID; config is resolved per project directory.
- Closing a conversation's editor tab does **not** stop its turn. Permission and
  question requests stay pending in session state, and a desktop notification is
  raised if notifications are enabled.
- Exiting the IDE or closing a project with running conversations shows a
  confirmation dialog ("Stop and Exit" / "Stop and Close").

## Finding things in the IDE

| Task | Where |
| --- | --- |
| Open the panel | `DevEco Code` tool window (left stripe) |
| Global search | Search icon in the tool window title: All / Chats / Files / Settings |
| New conversation | `New Conversation` in the sessions panel, or the `New Session` main-toolbar button |
| Conversation list | Sessions panel: Pinned / Recent sections; sort by last updated or manual order |
| Session actions | Right-click a row: pin, rename, archive, delete, stop; batch select for archive/delete |
| Send selected code | Editor selection → context menu → `DevEco Code` → `Quick Chat` |
| Conversation view | Opens as an editor tab; it can be reopened from the sessions panel |
| Changes / files / artifacts | Extension panel tabs: Changes, Files, Artifacts |
| Preview / shell | Extension panel tabs: Browser, Terminal |
| Parallel work | Extension panel tabs: Side Chat (fork of the current conversation), Subagent |
| Settings | Settings → AI group. Page IDs: `ai.coding.general`, `ai.coding.models`, `ai.coding.mcp`, `ai.coding.skill`, `ai.coding.archived`. The tool window sidebar's Models/MCP/Skill links open the same pages. |
| Archived conversations | Settings → AI → Archive (restore or permanently delete) |

Composer controls:

- `@` adds context: project files/folders, tasks from this conversation, open web
  pages (title + link only), terminal output, and subagents. Attachments accept
  text and images only; images require a model that supports image input.
- `/` opens Recent, Subagents, Skills, Commands, and Models. `/compact` and
  `/new` run client-side; everything else comes from the backend. Skills can be
  pinned in the popup.
- The model selector also offers reasoning-effort variants when the model
  supports them, and an `Auto` choice.
- The permission selector chooses `Request approval` or `Full access` per
  conversation. Full access has an explicit risk confirmation.
- While the agent is running, the composer either queues the next prompt or
  steers it at the next turn boundary, depending on Settings → AI → General.

Session view:

- Changes has ranges: Last turn, Uncommitted, Unstaged, Staged, Committed,
  Branch. Per-turn changes can be reverted and restored.
- Side Chat forks the conversation and runs alongside it; closing a side chat
  deletes it after confirmation.
- Subagents show inline results and a details view with their own transcript.
- Message actions include copy, edit (revert + resend), fork from here,
  like/dislike/report, and in-conversation find.
- The context usage meter shows context consumption and reports when the limit
  is reached; start a new conversation or compact.

## Storage layout

The storage root is **per DevEco Studio version**, under the IDE system/cache
directory:

```
<IDE system dir>/deveco-code/v1
```

Typical locations:

- Windows: `%LOCALAPPDATA%\<ide-cache-root>\DevEcoStudio<version>\deveco-code\v1`
- macOS: `~/Library/Caches/<ide-cache-root>/DevEcoStudio<version>/deveco-code/v1`

Replace `<ide-cache-root>` with the IDE cache folder name used by the local
installation.

Use `<storage>` below as that directory.

| Data | Path |
| --- | --- |
| Global config | `<storage>/config/deveco.jsonc` (or `deveco.json`; legacy `config.json`) |
| Global skills | `<storage>/config/skills/<name>/SKILL.md` |
| Global AGENTS.md | `<storage>/config/AGENTS.md` |
| Project config | `<storage>/config/projects/<project-id>/.deveco/deveco.json(c)` |
| Project skills | `<storage>/config/projects/<project-id>/.deveco/skills/<name>/SKILL.md` |
| Credentials | `<storage>/data/auth.json`, `<storage>/data/mcp-auth.json`; token/key material under `<storage>/config/` (including `keys/`) |
| Session database | `<storage>/data/deveco-<channel>.db` (stable channel: `deveco-stable.db`) |
| Extracted built-in skills | `<storage>/data/skills/<name>/` (regenerated when the CLI version or embedded skill hash changes; do not edit) |
| Backend log | `<storage>/data/log/deveco.log` |
| Backend UI state | `<storage>/state/kv.json` (e.g. analytics flag) |
| Improvement consent | `<storage>/state/improvement-consent.json` |
| Plugin-only state | `<storage>/state/plugin/{global,projects/<hash>}/` |
| CodeGenie migration state | `<storage>/config/codegenie-migration.json` |

`<project-id>` is derived by the backend, not chosen by the user: a hash of the
Git remote, else the Git root, else the directory path, then sanitized for the
filesystem. Do not guess this directory; use the Skill/MCP settings pages to
resolve it, or inspect `<storage>/config/projects/`.

Plugin UI preferences are split between the IDE config directory and plugin
state under the storage root:

- Global skill enable/disable: `deveco-skill-state.xml` in the IDE config dir.
- Project skill enable/disable: `<project>/.idea/deveco-skill-state.properties`.
- Notification mode: `deveco-attention.xml` in the IDE config dir.
- Project session UI state, pins, archival markers, drafts, and view state:
  `<storage>/state/plugin/`. Full session records live in
  `<storage>/data/deveco-<channel>.db`.

## Configuration

### Which files the plugin reads

In plugin mode the backend sets `DEVECO_RUNTIME_MODE=deveco-studio`. That turns
off most CLI config discovery:

| Source | Loaded in plugin mode? |
| --- | --- |
| `<storage>/config/config.json`, `deveco.json`, `deveco.jsonc` | Yes (in that order; later wins) |
| `<storage>/config/projects/<project-id>/.deveco/deveco.json(c)` | Yes, merged after global |
| `<repo>/deveco.json`, `<repo>/deveco.jsonc` | No |
| `<repo>/.deveco/` config, commands, skills, plugins | No |
| `~/.config/deveco/` | No |
| `DEVECO_CONFIG`, `DEVECO_CONFIG_DIR`, `DEVECO_CONFIG_CONTENT` | No |
| Project `AGENTS.md` files and `<storage>/config/AGENTS.md` | Yes |

Within one directory, `deveco.json` loads before `deveco.jsonc`, so `.jsonc`
wins. Global config is seeded as `deveco.jsonc` on first start. UI edits to
models and MCP write the global config. Project instructions (`AGENTS.md`) are
still loaded even though repository config files are not.

### Shape

The schema is the same as the CLI: **<https://opencode.ai/config.json>**. Every
config file should declare `"$schema": "https://opencode.ai/config.json"`.
Unknown top-level keys are rejected, and the backend hard-fails at startup, so
fetch and read the schema instead of guessing a field.

Plugin-relevant keys:

```jsonc
{
  "$schema": "https://opencode.ai/config.json",

  // Providers and model defaults
  "model": "provider/model-id",
  "small_model": "provider/model-id",
  "provider": { "myprovider": { "options": {} } },

  // Agents and slash commands are usually files; inline definitions also work
  "agent": { "my-agent": { "description": "...", "mode": "subagent" } },
  "command": { "my-command": { "description": "...", "template": "..." } },

  // Skills: object with paths and/or urls, never an array
  "skills": { "paths": ["/abs/path/to/skills"], "urls": [] },

  // MCP servers: command is always an array; type is required
  "mcp": {
    "my-server": { "type": "local", "command": ["npx", "-y", "pkg"] }
  },

  // Permission rules: last matching rule wins
  "permission": {
    "bash": { "*": "ask", "git *": "allow" },
    "edit": { "*.env": "ask", "*": "allow" }
  },

  // Plugins are an array of specs or [spec, options] tuples
  "plugin": ["./local-plugin.ts"]
}
```

- `mcp[name].command` is an array of strings, never a single string.
- `mcp[name].type` is `"local"` or `"remote"`; remote requires `url`.
- `skills` is an object with `paths`/`urls`; a plain array is invalid.
- `agent`, `command`, and `mcp` are objects keyed by name, not arrays.
- `permission` is an action string or an object keyed by tool name. Insertion
  order matters: broad rules first, narrow rules last.
- API keys belong in the Models UI or the encrypted credential store, never in
  a config file you write.

### Agents, commands, skills, plugins as files

In plugin mode these are discovered from the two config directories:

- Global: `<storage>/config/agent(s)/<name>.md`, `.../command(s)/<name>.md`,
  `.../skills/<name>/SKILL.md`, `.../plugin(s)/*.{ts,js}`, `.../tool(s)/*.{ts,js}`
- Project: the same folders under
  `<storage>/config/projects/<project-id>/.deveco/`

They are **not** discovered from the repository's `.deveco/` in plugin mode.
If the user wants a project-scoped agent/command/skill, put it in the isolated
project config directory, or install it through Settings → AI → Skill.

### Applying changes

- Model, MCP, and Skill changes made through settings apply through a backend
  config refresh; importing a skill also refreshes the backend instance so it
  loads without restarting the IDE.
- Hand edits to `deveco.json(c)`, agent files, command files, skill files, or
  plugin files are read when the backend starts. **Restart DevEco Studio** after
  hand edits; the running backend keeps its already-loaded config.
- If a hand-edited config breaks startup (tool window cannot connect), move the
  bad file aside, restart, fix it in a scratch copy, then restore. Validate
  against the schema before writing.

## Skills

- Locations: `<storage>/config/skills/<name>/SKILL.md` (global) and
  `<storage>/config/projects/<project-id>/.deveco/skills/<name>/SKILL.md`
  (project). `skills.paths` can add more directories; a relative path resolves
  against the project directory.
- External interoperability directories (`~/.claude/skills`, `~/.agents/skills`)
  are **not** scanned in plugin mode.
- Settings → AI → Skill imports a folder or `.zip` containing exactly one
  `SKILL.md`; it rejects symlinks, duplicate names in the same scope, names that
  are not `[A-Za-z0-9][A-Za-z0-9._-]{0,127}`, and a missing frontmatter `name`
  or empty body.
- The directory name and frontmatter `name` must match. The IDE keys its slash
  list and enable/disable state by the directory name and joins it with the
  backend's frontmatter name.
- A skill without a `description` is omitted from the automatic
  `<available_skills>` list, but it is still loaded and can be invoked as a `/`
  command or by name. Build-embedded skills fail validation when the
  description is missing.
- Built-in skills are read-only and always enabled. A same-named global user
  skill is ignored in favor of the built-in; user skills are also de-duplicated
  by name across scopes, so avoid reusing a built-in name.
- The `/` popup only shows skills the backend has loaded (plus built-ins). If a
  skill is missing there, check location, name match, enabled toggle, duplicate
  name, and restart.
- Built-in skills are installed from the bundled CLI; do not hand-edit the
  extracted copy under the runtime skills directory. Edit
  `packages/opencode/resources/skills/<name>/` (or the plugin overlay under
  `packages/opencode/resources/plugin-skills/`) in the repository instead.

## MCP servers

- Settings → AI → MCP Services edits **global** servers, writing the
  `mcp` section of `<storage>/config/deveco.json(c)`.
- The editor takes one JSON object whose single root key is the server name.
  `type` must be `"local"` or `"remote"`; local needs `command` as a string
  array; remote needs a parseable `url`.
- A project-level server with the same name shadows the global one; the global
  page marks it read-only and refuses to add a shadowed name. Edit project-scope
  MCP by hand in the project config file.
- `ide` is a reserved server name injected by the plugin for IDE tools. Do not
  add a server named `ide`.
- OAuth-protected servers need the OAuth client registration info (for example
  `clientId`) in the server configuration before authentication. Renaming a
  server deletes and recreates it, resets the connection, and OAuth servers must
  re-authenticate.
- "Reconnect" retries a failed server. Some tools may be disabled for the
  server; check the server's tool list.

## Models and providers

- Settings → AI → Models lists providers and models, with search, add, edit,
  delete, and a Reset API key action.
- Add flow: choose a provider from the catalog and an API key, or use the manual
  tab (provider name, URL, protocol, optional API key, model ID). Protocols are
  OpenAI-compatible, OpenAI, and Anthropic. Newly added models are added to the
  model list automatically.
- API keys added through the UI are stored in the encrypted credential store
  (`auth.json` + key material), not written into the JSON config.
- "Open Model Configuration File" opens the first existing file among
  `<storage>/config/deveco.jsonc`, `deveco.json`, `config.json`, creating
  `deveco.jsonc` with the schema if none exists.
- Model availability depends on the IDE account state and any configured
  third-party providers. Do not promise a specific free model; tell the user to
  check the selector.
- A model removed from the settings is flagged; a conversation using it fails
  with "model no longer exists" until the user switches models.

## Permissions

- `Request approval` (default) prompts for sensitive tool calls. `Full access`
  auto-approves and warns that commands, files, and network access become
  unrestricted. The choice is per conversation.
- Permission cards offer Allow once, Always allow, and Reject. "Always allow"
  records a rule for that target. For external-directory access it covers only
  the shown directory and expires when DevEco Code restarts.
- Config-level `permission` rules still apply underneath the selector; use them
  for durable policy (for example, deny edits under a migration directory or
  allow `git *`). Rules are evaluated last-match-wins.
- A pending permission or question shows an in-conversation card, a desktop
  notification, and a card action; it survives closing the editor tab.

## Agents, modes, commands

- Modes come from the backend: Build (default), Plan (read-only planning), and
  Ask (read-only Q&A).
- `/goal` is a built-in command, not a mode: it runs the Build agent with
  `loop: true` and writes `{PROJECT_ROOT}/spec/{feature_name}/spec.md`,
  `plan.md`, and `tasks.md`.
- Built-in commands: `/compact`, `/new` (client-side), `/debug`, `/explore`,
  `/general`, `/goal`, `/init`, `/review`, `/analyze`, plus built-in skills such
  as `/hmos-arkui-develop-skill`, `/hmos-dfx-analyzer`,
  `/hmos-design-to-arkts`, `/ui-verification-with-deeplink`, `/deveco-cli`, and
  `/customize-deveco`.
- Custom commands: `<name>.md` in a config `command/` (or `commands/`) folder,
  with frontmatter `description`, `agent`, `model`, `variant`, `subtask`, `loop`;
  the body is the template (`$ARGUMENTS`, `$1`, `$2`, …). They appear in `/`.
- Custom agents: `<name>.md` in a config `agent/` (or `agents/`) folder. The
  body is the prompt; frontmatter supports `name`, `model`, `variant`,
  `description`, `mode`, `hidden`, `color`, `steps`, `options`, `permission`,
  `disable`, `temperature`, `top_p`, `tools`, `loop`.
- `default_agent` must reference a non-hidden primary agent.
- Subagents are spawned by the `task` tool; their results render inline and in
  the Subagent panel. Background subagents can outlive the turn.

## IDE integration details

- The plugin injects a per-session MCP server named `ide` backed by DevEco
  Studio. It exposes a whitelist of IDE tools: read file text, list a directory
  tree, glob/name/symbol/text/regex search, list open files, open/create/replace
  file, and locate FaultLog/OA log dependency paths. Build, run, terminal,
  refactoring, and VCS IDE tools are deliberately not exposed; the agent uses
  its own permission-gated tools instead.
- Quick Chat sends the selected range as a file reference (path, line range,
  selected text) into the open conversation or a new one.
- The status bar on the sessions panel reflects backend connection and running
  conversations; the conversation tab shows generating/stopping states.
- Desktop notifications cover completion, failure, permission requests, and
  questions. Modes: Never, Only when not viewing the notified session, Always.
  The middle mode suppresses only the session the notification belongs to; other
  sessions or a background IDE still alert.
- Settings → AI → General also holds Queue vs Steer for prompts sent while
  running, the anonymous statistics switch (default on), the Tool Improvement
  Program switch (default off; first-party models only), and notification mode.
- CodeGenie migration: when old data is detected, a prompt bar in the tool
  window imports global/project skills and MCP servers. Plaintext secrets in MCP
  entries are intentionally not migrated. Reset the prompt by deleting
  `<storage>/config/codegenie-migration.json` and restarting.
- Version inheritance: the first run of a new DevEco Studio version copies
  sessions, login, config, and state from the newest older `DevEcoStudio*`
  storage root before the backend starts. A failed attempt is retried on a later
  start. Do not delete old roots while investigating missing data.

## Troubleshooting

| Symptom | What to check |
| --- | --- |
| Tool window shows Disconnected / Connection failed | `<storage>/data/log/deveco.log` and the IDE log. A broken global/project config or undecryptable credentials can prevent the backend from starting or loading the project instance. Fix or move the config file, then restart. |
| Config edits have no effect | Wrong file: the plugin ignores repo `deveco.json` and `~/.config/deveco`. Edit `<storage>/config/...` and restart. |
| Skill missing from `/` | Location, directory/frontmatter name match, disabled toggle, duplicate name, or restart. Project skills do not live in the repo's `.deveco/`. |
| Skill not offered for automatic selection | Missing `description`: it is excluded from `<available_skills>` but still callable via `/` or by name. |
| MCP server connects but tool calls fail | Server enabled, tools enabled, OAuth completed, project-level shadow, timeout, then Reconnect. `ide` is reserved. |
| Permission prompt never appears | Check the conversation's permission mode; a pending request may need the editor reopened. Full access auto-approves. |
| "Model no longer exists" | The model was deleted in settings; switch models. |
| "Credits exhausted" | Top up, or configure a third-party provider API key in Models. |
| Revert/restore a turn fails | The turn has no complete file snapshot, the file was modified, renamed, or unsaved, or a previous revert is pending. |
| Credentials cannot be decrypted | Remove `<storage>/data/auth.json`, `<storage>/config/token.dek`, `<storage>/config/token.enc`, and `<storage>/config/keys/*.bin`, then sign in again. This matches the CLI's `deveco auth reset`. |
| Archived conversation disappeared | Restore it in Settings → AI → Archive. |
| Missing data after an IDE upgrade | Check the previous version's storage root; inheritance runs on first launch of the new version and retries on a later start if it failed. |

## Rules when proposing edits

- Prefer the settings UI for models, MCP, and skills. Use file edits only for
  what the UI cannot express: permission rules, agents, commands, references,
  project-scoped MCP, plugins.
- Never edit `<storage>/state/`, the session database, `auth.json`, `mcp-auth.json`,
  or key files by hand.
- Never put secrets in a config file. Use the Models UI or the credential store.
- Preserve `$schema` and unrelated fields. Back up before rewriting a config.
- If unsure of a field's shape, fetch <https://opencode.ai/config.json> and read
  it. The backend rejects unknown top-level keys and fails to start.
- For a project-scoped change, write the isolated project config directory, not
  the repository `.deveco/`.
- After saving a hand-edited config, agent, command, skill, or plugin file, tell
  the user to restart DevEco Studio. Changes made through settings generally do
  not need a restart.