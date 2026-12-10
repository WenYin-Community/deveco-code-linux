/**
 * Auto Memory Extraction Agent Module
 * Handles forked agent execution for auto memory extraction
 *
 * Pattern: create child session -> prompt (fire-and-forget) -> return
 * The forked agent completes all work autonomously.
 */

import type { OpencodeClient } from '@opencode-ai/sdk'
import { logger } from '../util/logger'
import {
  setSessionPermissions,
  getExtractionPermissionRules,
  createForkedChildSession,
  type ForkedSessionInfo,
  type ForkMemoryConfig,
} from '../util/forkManager'
import type { ExtractionConfig, SkillConfig } from './types'
import type { ExtractionPendingContext } from './extractionThreshold'
import type { ReviewMode } from './extractionRunner'
import { SKILL_CREATION_GUIDANCE, SKILL_UPDATE_GUIDANCE } from '../skills/prompts'
import { MEMORY_AGENT } from '@/agent/reserved'

// Retired extraction.extractionAgent values are reported once per process:
// the default log level is 'error', so a per-extraction warning would either be
// invisible or flood the log for users who raise the level.
let reportedRetiredExtractionAgent = false

function reportRetiredExtractionAgent(configured: string): void {
  if (configured === MEMORY_AGENT || reportedRetiredExtractionAgent) return
  reportedRetiredExtractionAgent = true
  logger.error('[ExtractionAgent]', 'extraction.extractionAgent="' + configured + '" is deprecated and ignored; memory requests always use the "' + MEMORY_AGENT + '" agent. Configure agent.memory in deveco.json instead.')
}

export interface ExtractionAgentContext {
  client: OpencodeClient
  sessionID: string
  directory?: string
  pendingContext: ExtractionPendingContext
  config: ExtractionConfig
  memoryRoot: string
  prompt: string
  reviewMode?: ReviewMode
  skillConfig?: SkillConfig
  forkConfig?: ForkMemoryConfig
}

export interface ExtractionAgentResult {
  success: boolean
  childSessionID?: string
  error?: string
  method: "fire_and_forget" | "fork_failed" | "prompt_failed"
}

async function configureChildSession(context: ExtractionAgentContext, childSessionID: string): Promise<void> {
  const includeSkills = context.reviewMode === 'combined' || context.reviewMode === 'skill-only'
  const configured = await setSessionPermissions(
    context.client, childSessionID, getExtractionPermissionRules(includeSkills, context.memoryRoot),
  )
  if (!configured) logger.warn('[ExtractionAgent]', 'Permission setup failed, agent may get stuck on tool approvals')
}

function sendExtractionPrompt(
  context: ExtractionAgentContext,
  childSessionID: string,
  model?: { providerID: string; modelID: string },
) {
  return context.client.session.promptAsync({
    path: { id: childSessionID },
    body: {
      parts: [{ type: 'text', text: buildExtractionPrompt(context.prompt, context.reviewMode) }],
      // Reserved internal identity; the gateway reads it from x-deveco-agent.
      agent: MEMORY_AGENT,
      ...(model ? { model } : {}),
    },
  })
}

function buildExtractionPrompt(basePrompt: string, reviewMode?: string): string {
  if (reviewMode === 'combined' || reviewMode === 'skill-only') {
    return `${basePrompt}\n\n${SKILL_CREATION_GUIDANCE}\n\n${SKILL_UPDATE_GUIDANCE}`;
  }
  return basePrompt;
}

export async function runExtractionAgent(
  context: ExtractionAgentContext
): Promise<ExtractionAgentResult> {
  const result: ExtractionAgentResult = {
    success: false,
    method: "fire_and_forget",
  }

  let childSessionID: string | undefined
  let forkInfo: ForkedSessionInfo | undefined

  try {
    forkInfo = await createForkedChildSession(
      context.client, context.sessionID, 'extraction', context.directory, context.forkConfig,
    ) ?? undefined

    if (!forkInfo) {
      result.error = "Failed to fork session"
      result.method = "fork_failed"
      return result
    }

    childSessionID = forkInfo.sessionID
    result.childSessionID = childSessionID
    logger.info('[ExtractionAgent]', 'Forked session:', childSessionID)

    await configureChildSession(context, childSessionID)
    reportRetiredExtractionAgent(context.config.extractionAgent)

    const promptResult = await sendExtractionPrompt(context, childSessionID, forkInfo.model)
    if (promptResult.error) {
      result.error = `Prompt failed: ${promptResult.error}`
      result.method = "prompt_failed"
      logger.error('[ExtractionAgent]', 'Prompt error:', promptResult.error)
      return result
    }

    result.success = true
    logger.info('[ExtractionAgent]', 'Prompt sent (fire-and-forget)')
    return result

  } catch (error) {
    result.error = error instanceof Error ? error.message : "Unknown error"
    return result
  }
}

