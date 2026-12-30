# Skill Authoring

How skills are stored, and how to add a built-in one.

## Where does a skill belong?

Decide by intent, not by convenience:

| Kind                | Source you edit                                                            | Runtime location                                                             | Use for                                                                         |
| ------------------- | -------------------------------------------------------------------------- | ---------------------------------------------------------------------------- | ------------------------------------------------------------------------------- |
| **Built-in (repo)** | `packages/opencode/resources/skills/<name>/SKILL.md` — the project owns it | `<deveco-code-package>/dist/skill/<name>/` for npm installs                   | Skills that must evolve with releases, be reviewed in a PR, or reach every user |
| **Harness**         | The Harness repository, or its pinned CLI package                          | `<harness-package>/dist/skill/<name>/`, registered by the plugin config hook  | CLI, ArkUI, DFX, One SDK and DeepLink verification Skills                       |
| **User (global)**   | `~/.config/deveco/skills/<name>/SKILL.md` — you own it                     | The same directory                                                           | Personal skills for one machine                                                 |
| **User (project)**  | `<repo>/.deveco/skills/<name>/SKILL.md` — you own it                       | The same directory                                                           | Skills that travel with a repository                                            |

If the project is expected to maintain the skill, it is built-in. A user directory
is a per-machine scratch space — the project cannot version, review, or ship what
lives there.

The reverse mistake is worse: a personal or experimental skill placed in
`resources/skills/` is compiled into the binary and shipped to every user, and
cannot be recalled from releases that already went out.

### Do not hand-edit the runtime directory

Standalone builds extract built-in Skills under `~/.local/share/deveco/skills/`.
Upgrades can replace local edits in both the extraction directory and npm package.
Under the IDE plugin the same directory lives under the DevEco Studio cache path.

### Every location that gets scanned

The two-mode split above is the decision you make. At runtime the loader scans
more than the directories named in the table:

| Location                                                     | Scope            | Default                                                          |
| ------------------------------------------------------------ | ---------------- | ---------------------------------------------------------------- |
| The host package's `dist/skill/` or the extraction directory  | builtin          | on                                                               |
| `<harness-package>/dist/skill/*/SKILL.md`                     | global           | on when Harness and default Skills are enabled                    |
| `<repo>/.deveco/{skill,skills}/`, walking up to the worktree | project          | on                                                               |
| `~/.config/deveco/skills/`, `~/.deveco/skills/`              | global           | on                                                               |
| `<repo>/.agents/skills/` and `~/.agents/skills/`, walking up | project / global | on                                                               |
| `<repo>/.claude/skills/` and `~/.claude/skills/`, walking up | project / global | **off** — `DEVECO_DISABLE_CLAUDE_CODE_SKILLS` defaults to `true` |
| `skills.paths` / `skills.urls` from config                   | per entry        | on when configured                                               |

`.agents/` and `.claude/` are interoperability paths for other tools, not this
project's convention. A skill the project maintains belongs in
`resources/skills/`, not in either of them. `.opencode/skills/` is **not**
scanned by this fork — it is an upstream leftover, and a skill placed there
never loads.

## How built-in skills are delivered

Host-owned Skills are embedded from `packages/opencode/resources/skills/`.
npm installs read the matching main package's `dist/skill/` directly. Studio,
standalone binaries and installs missing required files use the embedded copy.
Harness independently packages `deveco-cli`, `hmos-arkui-develop-skill`,
`hmos-dfx-analyzer`, `hmos-one-sdk-skill` and `ui-verification-with-deeplink`. Do not duplicate these
resources or add a CLI dependency to the host build.

- Build-time embedding: `packages/opencode/script/skill-sources.ts` (used by
  `build.ts`) → `DEVECO_DEFAULT_SKILLS` + `DEVECO_DEFAULT_SKILLS_HASH`
- Runtime extraction: `packages/opencode/src/skill/defaults.ts`

The hash covers the host-owned content, so the runtime marker is
`${version}+${hash}`: a same-version rebuild whose skill content changed still
re-extracts. Under `bun dev` there is no injected hash, the marker stays `local`,
and native extraction reads only `resources/skills/`. The installed Harness
dependency registers its `dist/skill/` directory in `skills.paths`. The host reads
each top-level manifest there in place. The user can toggle these global Skills.

For duplicate frontmatter names, the host's native Skills take precedence over
Harness. Both take precedence over copies in the standard global Skill roots:
the configured `config/skills/` directories (`~/.config/deveco/skills/`),
`~/.deveco/skills/`, `~/.agents/skills/`, and `~/.claude/skills/`, including
locally edited ones; a shadowed directory is skipped with its nested Skills.
Only successfully loaded names shadow configuration entries. When the built-in
`hmos-design-to-arkts` loads, the alias names `hmos-design2arkts` and
`hmos-d2a` are superseded in those same standard global roots; if the built-in
Skill does not load, the aliases stay available. Global sources configured
explicitly through `skills.paths` (including `~/` paths) and `skills.urls`
keep overriding the defaults and are not shadowed. Shadowed copies and
superseded aliases are logged.
The loader leaves legacy files in place and retains project overrides.

## Host-specific skills

A few skills should read differently in the CLI/TUI and in the DevEco Studio
plugin. Keep the shared version in `packages/opencode/resources/skills/` and put
a complete replacement (its own `SKILL.md`) in
`packages/opencode/resources/plugin-skills/<name>/`.

The plugin build (`integrations/intellij-plugin` `bundleLocalCli`) sets
`DEVECO_SKILL_VARIANT=plugin`; `packages/opencode/script/build.ts` then overlays
`resources/plugin-skills/` on the base skills and validates the combined set.
Same-named overlay skills replace the base skill; other skills are untouched.
The CLI/TUI build leaves the variable unset, so it keeps the base skill and the
overlay directory is never embedded.

`customize-deveco` uses this to ship plugin paths in the IDE and CLI paths in
the terminal without growing the TUI skill.

Any prebuilt CLI bundled by the plugin must also be built with
`DEVECO_SKILL_VARIANT=plugin`; reusing a CLI built without it silently ships the
CLI skill. The build now fails when the overlay is empty, adds an unknown
skill name, or omits the required `customize-deveco` override.

## Adding a built-in skill

Creating the directory is not enough. The build and extraction pipeline discovers
a new skill automatically, but several **hand-maintained lists** do not — update
all of them:

1. **`packages/opencode/resources/skills/<name>/SKILL.md`** — the skill itself
   (see format below). For a CLI-sourced skill, add its name to
   the Harness CLI Skill whitelist instead and update its pinned CLI version.
   If the skill needs a plugin-only version, add the replacement under
   `packages/opencode/resources/plugin-skills/<name>/` as described above.
2. **`packages/opencode/src/tool/skill.ts`** — `DevEcoRequiredSkills`. Add the
   skill **only if** it needs the HarmonyOS SDK; membership makes the skill fail
   to load when `DEVECO_HOME` is unset.
3. **`CommandKind.kt` in the IntelliJ plugin's session model**
   — `DEVECO_DEFAULT_SKILLS` (command-kind fallback).
4. **`integrations/intellij-plugin/src/main/kotlin/org/deveco/code/session/ui/composer/SlashCommandPopup.kt`**
   — `KNOWN_COMMANDS` (slash-command description key).
5. **`integrations/intellij-plugin/src/main/resources/messages/MyMessageBundle.properties`**
   and **`MyMessageBundle_zh_CN.properties`** — two keys per skill
   (`slash.command.<name>` and `slash.command.<name>.desc`), in both locales.
6. **`docs/deveco-code-docs.html`** — the built-in skill table.

Verify:

```sh
cd packages/opencode && bun run build
```

The log must print `Loaded N host skills (hash=…) [name=digest …]`. A plugin
build also prints `Applied plugin skill overlay: …`; the overlay replaces
same-named skills, so N stays the same while the combined hash changes. The
build fails if the overlay is empty, adds an unknown skill name, or omits a
required override.

> **These lists have drifted before.** The runtime handles a rename by rebuilding
> the directory wholesale, but the lists above are not rebuilt — a rename or a
> delete must be applied to all six places by hand.

## `SKILL.md` format

Frontmatter:

- `name` — **required**. Lowercase, hyphen-separated, at most 64 characters. By
  convention it matches the directory name. The CLI never checks this, but the
  IDE does rely on it: for **user** skills the IDE keys its slash-command list
  by the _directory_ name and joins it against the backend's _frontmatter_ names,
  so a mismatch makes the skill disappear from the IDE's `/` popup and its
  enable/disable toggle stop working. Keep the two identical.
- `description` — **required for embedded skills**. Without one the skill is
  omitted from the automatic `<available_skills>` list, but it is still loaded
  and callable as a `/` command or by name. `validateSkills` fails the build for
  an embedded skill with no description.
- `license`, `compatibility`, `metadata` — optional.

`packages/opencode/resources/skills/customize-deveco/SKILL.md` is a worked example.

## Rules that are easy to get wrong

- **Never add a `.version` file.** The extractor writes that marker, and its
  presence is the only thing that marks a directory as program-owned. Adding one
  to a user skill gets it deleted on the next upgrade; removing one from a
  built-in skill freezes it at its old content permanently.
- **In the extraction directory, marker files identify built-in skills.** Do not change that check
  to a name-based one.
- **Built-in skills are never written to a user directory**, and user skills are
  never loaded from `resources/skills/` at runtime.
- `Defaults.ensure()` runs under `Effect.orDie`; an unhandled failure aborts
  instance creation. New filesystem work inside it needs its own `Effect.catch`.

## Related

- [ARCHITECTURE.md](../ARCHITECTURE.md) → "Skill Storage Invariant"
- [AGENTS.md](../AGENTS.md) → "Skills"

Harness ships the DFX companion file list in the skill's `FILES.md`. The host reads it through the generic skill loader.
