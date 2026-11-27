import { describe, expect, it } from "bun:test"
import { McpCoalesce } from "../../src/mcp/coalesce"

const delay = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms))

describe("mcp single flight", () => {
  it("joins an identical in-flight operation instead of running it twice", async () => {
    let runs = 0
    const first = McpCoalesce.singleFlight("join", "payload", async () => {
      runs++
      await delay(30)
      return "result"
    })
    const second = McpCoalesce.singleFlight("join", "payload", async () => {
      runs++
      return "should not run"
    })

    expect(await first).toBe("result")
    expect(await second).toBe("result")
    expect(runs).toBe(1)
  })

  it("serializes different payloads on the same key", async () => {
    const order: number[] = []
    const first = McpCoalesce.singleFlight("serialize", "a", async () => {
      await delay(30)
      order.push(1)
      return 1
    })
    const second = McpCoalesce.singleFlight("serialize", "b", async () => {
      order.push(2)
      return 2
    })

    expect(await second).toBe(2)
    expect(await first).toBe(1)
    expect(order).toEqual([1, 2])
  })

  it("starts a fresh run once the previous one settled", async () => {
    let runs = 0
    const run = () =>
      McpCoalesce.singleFlight("settle", "payload", async () => {
        runs++
        return runs
      })

    expect(await run()).toBe(1)
    expect(await run()).toBe(2)
  })

  it("lets a follower run after an in-flight failure", async () => {
    let runs = 0
    const failing = McpCoalesce.singleFlight("failure", "p", async () => {
      runs++
      throw new Error("boom")
    })
    const following = McpCoalesce.singleFlight("failure", "q", async () => {
      runs++
      return "ok"
    })

    await expect(failing).rejects.toThrow("boom")
    expect(await following).toBe("ok")
    expect(runs).toBe(2)
  })
})
