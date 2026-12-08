import { describe, expect } from "bun:test"
import { Effect } from "effect"
import { LayerNode } from "@opencode-ai/core/effect/layer-node"
import { SessionProjector } from "@opencode-ai/core/session/projector"
import { SessionGoal } from "@/session/goal"
import { Session } from "@/session/session"
import { MessageID, type SessionID } from "@/session/schema"
import { testEffect } from "../lib/effect"
import { SessionV1 } from "@opencode-ai/core/v1/session"
import { ProviderV2 } from "@opencode-ai/core/provider"
import { ModelV2 } from "@opencode-ai/core/model"

const it = testEffect(LayerNode.buildLayer(LayerNode.group([SessionGoal.node, Session.node, SessionProjector.node])))
 
const addUserMessage = (sessions: Session.Interface, sessionID: SessionID) =>
  sessions
    .updateMessage({
      id: MessageID.ascending(),
      sessionID,
      role: "user",
      time: { created: Date.now() },
      agent: "build",
      model: { providerID: ProviderV2.ID.make("test"), modelID: ModelV2.ID.make("test-model") },
    })
    .pipe(Effect.map((message) => message.id))

describe("session goal", () => {
  it.instance("persists lifecycle state in session metadata", () =>
    Effect.gen(function* () {
      const sessions = yield* Session.Service
      const goals = yield* SessionGoal.Service
      const session = yield* sessions.create({ metadata: { retained: true } })

      const started = yield* goals.start(session.id, "  finish the feature  ")
      expect(started.replaced).toBe(false)
      expect(started.goal.objective).toBe("finish the feature")
      expect(started.goal.status).toBe("active")
      expect((yield* sessions.get(session.id)).metadata?.retained).toBe(true)

      const messageID = MessageID.ascending()
      const bound = yield* goals.bindPrompt({ sessionID: session.id, createdAt: started.goal.createdAt, messageID })
      expect(bound?.sourceMessageID).toBe(messageID)

      const paused = yield* goals.pause(session.id, "model failure")
      expect(paused?.status).toBe("paused")
      expect(paused?.reason).toBe("model failure")
      expect(paused?.sourceMessageID).toBeNull()

      const admissionFailure = new Error("failed to write continuation")
      expect(
        yield* goals.resume(session.id, { admitPrompt: () => Effect.fail(admissionFailure) }).pipe(Effect.flip),
      ).toBe(admissionFailure)
      expect(yield* goals.get(session.id)).toEqual(paused)

      const resumed = yield* goals.resume(session.id, { admitPrompt: () => addUserMessage(sessions, session.id) })
      expect(resumed?.status).toBe("active")

      const completed = yield* goals.complete(session.id, "tests passed")
      expect(completed?.status).toBe("complete")
      expect(completed?.reason).toBe("tests passed")
      expect(SessionGoal.fromMetadata((yield* sessions.get(session.id)).metadata)?.status).toBe("complete")

      expect(yield* goals.clear(session.id)).toBe(true)
      expect(yield* goals.get(session.id)).toBeNull()
      expect((yield* sessions.get(session.id)).metadata?.retained).toBe(true)
    }),
  )

  it.instance("reports replacement only for unfinished goals", () =>
    Effect.gen(function* () {
      const sessions = yield* Session.Service
      const goals = yield* SessionGoal.Service
      const session = yield* sessions.create({})

      const first = yield* goals.start(session.id, "goal A")
      const replacement = yield* goals.start(session.id, "goal B")
      expect(replacement.replaced).toBe(true)
      expect(replacement.goal.createdAt).toBeGreaterThan(first.goal.createdAt)
      yield* goals.complete(session.id)
      expect((yield* goals.start(session.id, "goal C")).replaced).toBe(false)
    }),
  )

  it.instance("a forked session does not inherit the goal loop", () =>
    Effect.gen(function* () {
      const sessions = yield* Session.Service
      const goals = yield* SessionGoal.Service
      const session = yield* sessions.create({ metadata: { retained: true } })
      yield* goals.start(session.id, "goal A")

      const forked = yield* sessions.fork({ sessionID: session.id })
      expect(yield* goals.get(forked.id)).toBeNull()
      expect(forked.metadata?.retained).toBe(true)
      expect((yield* goals.get(session.id))?.status).toBe("active")
    }),
  )

  it.instance("a subagent loop records the goal it runs under", () =>
    Effect.gen(function* () {
      const sessions = yield* Session.Service
      const goals = yield* SessionGoal.Service
      const parent = yield* sessions.create({})
      const child = yield* sessions.create({ parentID: parent.id })
      const owner = (yield* goals.start(parent.id, "parent goal")).goal

      const started = yield* goals.start(child.id, "sub goal", {
        agent: "looper",
        owner: { sessionID: parent.id, createdAt: owner.createdAt },
      })
      expect(started.goal.owner).toEqual({ sessionID: parent.id, createdAt: owner.createdAt })
      expect(yield* goals.interrupted(parent.id)).toEqual([
        { sessionID: child.id, agent: "looper", objective: "sub goal" },
      ])

      // A replaced owner goal no longer lists the old goal's subagent loops.
      yield* goals.start(parent.id, "another goal")
      expect(yield* goals.interrupted(parent.id)).toEqual([])
    }),
  )

  it.instance("anchors a resumed goal to the admitted continuation", () =>
    Effect.gen(function* () {
      const sessions = yield* Session.Service
      const goals = yield* SessionGoal.Service
      const session = yield* sessions.create({})
      const started = yield* goals.start(session.id, "resumed goal")
      const userID = yield* addUserMessage(sessions, session.id)
      yield* goals.bindPrompt({ sessionID: session.id, createdAt: started.goal.createdAt, messageID: userID })

      const previousAssistant = yield* sessions.updateMessage({
        id: MessageID.ascending(),
        sessionID: session.id,
        parentID: userID,
        role: "assistant",
        mode: "build",
        agent: "build",
        path: { cwd: ".", root: "." },
        cost: 0,
        tokens: {
          input: 100,
          output: 0,
          reasoning: 0,
          cache: { read: 0, write: 0 },
        },
        modelID: ModelV2.ID.make("test-model"),
        providerID: ProviderV2.ID.make("test"),
        time: { created: Date.now(), completed: Date.now() },
      } satisfies SessionV1.Assistant)

      yield* goals.pause(session.id, "stopped by user")
      const resumed = yield* goals.resume(session.id, { admitPrompt: () => addUserMessage(sessions, session.id) })
      const resumeParent = resumed?.sourceMessageID
      expect(resumeParent).not.toBe(userID)
      if (!resumeParent) throw new Error("missing continuation prompt")
      expect(yield* goals.canUpdateFrom(session.id, previousAssistant.id)).toBe(false)

      const resumedAssistantID = MessageID.ascending()
      yield* sessions.updateMessage({
        id: resumedAssistantID,
        sessionID: session.id,
        parentID: resumeParent,
        role: "assistant",
        mode: "build",
        agent: "build",
        path: { cwd: ".", root: "." },
        cost: 0,
        tokens: {
          input: 0,
          output: 0,
          reasoning: 0,
          cache: { read: 0, write: 0 },
        },
        modelID: ModelV2.ID.make("test-model"),
        providerID: ProviderV2.ID.make("test"),
        time: { created: Date.now(), completed: Date.now() },
      } satisfies SessionV1.Assistant)
      expect(yield* goals.canUpdateFrom(session.id, resumedAssistantID)).toBe(true)
    }),
  )

  it.instance("ignores dropped budget, usage and timing fields and rejects goals without an agent", () =>
    Effect.gen(function* () {
      const sessions = yield* Session.Service
      const session = yield* sessions.create({
        metadata: {
          deveco_goal: {
            objective: "legacy",
            status: "active",
            createdAt: 1,
            updatedAt: 1,
            activeSince: 1,
            elapsedMilliseconds: 0,
            sourceMessageID: null,
            reason: null,
            usedTokens: 0,
            agent: "build",
            tokenBudget: 1_000,
            budgetExhaustedAt: 5,
          },
        },
      })
      const metadata = (yield* sessions.get(session.id)).metadata
      const goal = SessionGoal.fromMetadata(metadata)
      expect(goal).toMatchObject({ objective: "legacy", status: "active", agent: "build" })
      expect(goal).not.toHaveProperty("usedTokens")
      expect(goal).not.toHaveProperty("activeSince")
      expect(goal).not.toHaveProperty("elapsedMilliseconds")
      expect(goal).not.toHaveProperty("tokenBudget")
      expect(goal).not.toHaveProperty("budgetExhaustedAt")

      // Goals stored before loop commands carry no agent and are no longer read.
      const { agent: _, ...preLoop } = metadata?.deveco_goal as Record<string, unknown>
      expect(SessionGoal.fromMetadata({ deveco_goal: preLoop })).toBeNull()
    }),
  )
})
