import { describe, expect, it } from "bun:test"
import type { Tool } from "@modelcontextprotocol/sdk/types.js"
import { McpDetail } from "../../src/mcp/detail"

const tool = (name: string, description: string, inputSchema: Tool["inputSchema"]): Tool =>
  ({ name, description, inputSchema }) as Tool

describe("mcp detail masking", () => {
  it("masks sensitive string values by key name, recursively", () => {
    expect(
      McpDetail.mask({
        command: ["npx", "visible"],
        environment: { MY_TOKEN: "secret", PATH_OK: "kept" },
        headers: { Authorization: "Bearer x" },
        oauth: { clientSecret: "hidden", clientId: "kept" },
        nested: { apiKey: "gone", plain: "kept" },
      }),
    ).toEqual({
      command: ["npx", "visible"],
      environment: { MY_TOKEN: "****", PATH_OK: "kept" },
      headers: { Authorization: "****" },
      oauth: { clientSecret: "****", clientId: "kept" },
      nested: { apiKey: "****", plain: "kept" },
    })
  })
})

describe("mcp tools payload", () => {
  it("flattens json-schema parameters and marks required fields", async () => {
    const defs = [
      tool("create", "Create things", {
        type: "object",
        properties: {
          fileKey: { type: "string", description: "The key of the file" },
          depth: { type: "number" },
        },
        required: ["fileKey"],
      }),
      tool("bare", "No schema", { type: "object" }),
    ]

    const payload = await McpDetail.tools("srv", defs, { status: "connected" })
    expect(payload.name).toBe("srv")
    expect(payload.status).toEqual({ status: "connected" })
    expect(payload.total).toBe(2)
    expect(payload.tools[0]).toEqual({
      id: "srv_create",
      name: "create",
      description: "Create things",
      parameters: [
        { name: "fileKey", description: "The key of the file", required: true },
        { name: "depth", description: "", required: false },
      ],
    })
    expect(payload.tools[1].id).toBe("srv_bare")
    expect(payload.tools[1].parameters).toEqual([])
  })
})
