import { expect, test } from "bun:test"
import type { OpencodeClient } from "@opencode-ai/sdk"
import { BACKGROUND_AGENT_METADATA_KEY, createForkedChildSession } from "../../../src/plugin/memory/util/forkManager"

// The TUI stays silent for sessions carrying this marker (packages/tui
// feature-plugins/system/notifications.ts). Locking it here keeps the two sides
// of the contract from drifting apart when the plugin renames things.
test("forked agent sessions are marked as background work", async () => {
  const updates: Array<{ id: string; body: Record<string, unknown> }> = []
  const client = {
    session: {
      get: async ({ path }: { path: { id: string } }) => ({
        data: { id: path.id, title: "Parent session", metadata: { deveco_goal: { status: "active" } } },
      }),
      fork: async () => ({ data: { id: "ses_child" } }),
      update: async (args: { path: { id: string }; body: Record<string, unknown> }) => {
        updates.push({ id: args.path.id, body: args.body })
        return { data: { id: args.path.id } }
      },
    },
  }

  const info = await createForkedChildSession(client as unknown as OpencodeClient, "ses_parent", "extraction")

  expect(info?.sessionID).toBe("ses_child")
  // Title and marker travel in one update, so the session is already marked
  // before its first prompt can finish and fire a notification.
  expect(updates).toEqual([
    {
      id: "ses_child",
      body: {
        title: "🧠 记忆提取 — Parent session (@extraction subagent)",
        metadata: { deveco_goal: { status: "active" }, [BACKGROUND_AGENT_METADATA_KEY]: "extraction" },
      },
    },
  ])
}, 20000)
