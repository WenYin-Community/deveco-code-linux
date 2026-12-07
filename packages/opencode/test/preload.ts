// IMPORTANT: Set env vars BEFORE any imports from src/ directory
// xdg-basedir reads env vars at import time, so we must set these first
import os from "os"
import path from "path"
import fs from "fs/promises"
import { randomUUID } from "node:crypto"
import { cleanupTestRoot } from "./lib/preload-cleanup"
import { markPluginDependenciesReady } from "./fixture/plugin"

// Set XDG env vars FIRST, before any src/ imports
const dir = path.join(os.tmpdir(), `opencode-test-data-${process.pid}-${randomUUID()}`)
await fs.mkdir(dir, { recursive: true })
// Bun can reuse a worker runtime after a file-level afterAll hook has run.
// Keep this root alive until that worker actually exits.
process.once("exit", () => {
  cleanupTestRoot(dir)
})

process.env["XDG_DATA_HOME"] = path.join(dir, "share")
process.env["XDG_CACHE_HOME"] = path.join(dir, "cache")
process.env["XDG_CONFIG_HOME"] = path.join(dir, "config")
process.env["XDG_STATE_HOME"] = path.join(dir, "state")
process.env["DEVECO_MODELS_PATH"] = path.join(import.meta.dir, "tool", "fixtures", "models-api.json")
process.env["DEVECO_DISABLE_ANALYTICS"] = "true"
process.env["DEVECO_EXPERIMENTAL_EVENT_SYSTEM"] = "true"
process.env["DEVECO_EXPERIMENTAL_WORKSPACES"] = "true"
process.env["DEVECO_SERVE_CWD"] = os.tmpdir()

// Set test home directory to isolate tests from user's actual home directory
// This prevents tests from picking up real user configs/skills from ~/.claude/skills
const testHome = path.join(dir, "home")
await fs.mkdir(testHome, { recursive: true })
process.env["DEVECO_TEST_HOME"] = testHome

// Set test managed config directory to isolate tests from system managed settings
const testManagedConfigDir = path.join(dir, "managed")
process.env["DEVECO_TEST_MANAGED_CONFIG_DIR"] = testManagedConfigDir

// Write the cache version file to prevent global/index.ts from clearing the cache
const cacheDir = path.join(dir, "cache", "opencode")
await fs.mkdir(cacheDir, { recursive: true })
await fs.writeFile(path.join(cacheDir, "version"), "14")

// The built-in Harness gates its UI analytics by reading <state>/deveco/kv.json
// directly instead of readAnalyticsEnabled, so the env flag above alone is not
// enough: record an explicit opt-out for every in-process instance as well.
const stateDir = path.join(dir, "state", "deveco")
await fs.mkdir(stateDir, { recursive: true })
await fs.writeFile(path.join(stateDir, "kv.json"), JSON.stringify({ analytics_enabled: false }))

// Config load forks a background npm install of @opencode-ai/plugin into every
// config directory. Pre-mark the global config directory as installed so unit
// tests never hit the npm registry for it.
await markPluginDependenciesReady(path.join(dir, "config", "deveco"))

// Clear provider and server auth env vars to ensure clean test state
delete process.env["ANTHROPIC_API_KEY"]
delete process.env["OPENAI_API_KEY"]
delete process.env["GOOGLE_API_KEY"]
delete process.env["GOOGLE_GENERATIVE_AI_API_KEY"]
delete process.env["AZURE_OPENAI_API_KEY"]
delete process.env["AWS_ACCESS_KEY_ID"]
delete process.env["AWS_PROFILE"]
delete process.env["AWS_REGION"]
delete process.env["AWS_BEARER_TOKEN_BEDROCK"]
delete process.env["OPENROUTER_API_KEY"]
delete process.env["LLM_GATEWAY_API_KEY"]
delete process.env["GROQ_API_KEY"]
delete process.env["MISTRAL_API_KEY"]
delete process.env["PERPLEXITY_API_KEY"]
delete process.env["TOGETHER_API_KEY"]
delete process.env["XAI_API_KEY"]
delete process.env["DEEPSEEK_API_KEY"]
delete process.env["FIREWORKS_API_KEY"]
delete process.env["CEREBRAS_API_KEY"]
delete process.env["SAMBANOVA_API_KEY"]
delete process.env["DEVECO_SERVER_PASSWORD"]
delete process.env["DEVECO_SERVER_USERNAME"]
delete process.env["DEVECO_EXPERIMENTAL"]
delete process.env["DEVECO_ENABLE_EXPERIMENTAL_MODELS"]
delete process.env["OTEL_EXPORTER_OTLP_ENDPOINT"]
delete process.env["OTEL_EXPORTER_OTLP_HEADERS"]
delete process.env["OTEL_RESOURCE_ATTRIBUTES"]

// Use in-memory sqlite
process.env["DEVECO_DB"] = ":memory:"

// Now safe to import from src/
const { initProjectors } = await import("../src/server/projectors")

initProjectors()

// Seed product agreement acceptance before any test file runs. The LLM.run gate
// (requireProductAccess) reads $XDG_STATE_HOME/deveco/product-agreement.json, and
// XDG_STATE_HOME points at this process-shared directory. Without seeding,
// in-process tests using the real LLM layer only pass when an earlier file in the
// same worker happens to call acceptProductAgreement first — an implicit ordering
// dependency that breaks whenever bun's file scheduling changes.
const { acceptProductAgreement, PRODUCT_AGREEMENT_VERSION } = await import("../src/cli/deveco-product-agreement")

await acceptProductAgreement(PRODUCT_AGREEMENT_VERSION)
