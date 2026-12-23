import type { OpencodeClient } from '@opencode-ai/sdk'
import { logger } from '../util/logger'
import { isNotFoundError } from '../util/async'
import { registerForkSession, unregisterForkSession, backgroundAgentMetadata } from '../util/forkManager'
import type { SemanticSelectionConfig } from './types'
import { DEFAULT_SEMANTIC_SELECTION_CONFIG } from './types'
import { MEMORY_AGENT } from '@/agent/reserved'
import { isRecord } from '@/util/record'

/** Read the session model without trusting the generated SDK shape. */
function parentModelOf(data: unknown): { providerID: string; modelID: string } | undefined {
  if (!isRecord(data) || !isRecord(data.model)) return undefined
  const id = data.model.id
  const providerID = data.model.providerID
  if (typeof id !== 'string' || typeof providerID !== 'string') return undefined
  return { providerID, modelID: id }
}

// session.create's generated body type only carries `title`/`parentID`, while
// the route also accepts metadata; cast at this boundary instead of
// regenerating the SDK for one field.
type CreateBackgroundSession = (args: {
  body: { title?: string; metadata?: Record<string, unknown> }
}) => Promise<{ error?: unknown; data?: { id?: string } }>

export interface SelectionResult {
  name: string
  relevance: number
}

const SELECTION_PROMPT_TEMPLATE = `You are a memory selection agent. Given a user query and a list of available memories, select the most relevant ones.

## User Query
{{query}}

## Available Memories
{{manifest}}

## Instructions
1. Read the user query carefully
2. Evaluate each memory's relevance to the query
3. Select up to {{limit}} most relevant memories
4. Output ONLY a JSON array with the selected memory names and relevance scores (0-1)

## Output Format
Output ONLY a JSON array. No explanation. No markdown.
[{"name": "memory-name", "relevance": 0.9}, {"name": "another-name", "relevance": 0.7}]`

export class SemanticSelectionExecutor {
  private client: OpencodeClient
  private config: SemanticSelectionConfig
  private parentSessionID?: string
  // Cached from the fork check so resolving the model does not add a second GET.
  private parentModel?: { providerID: string; modelID: string }

  constructor(client: OpencodeClient, config: Partial<SemanticSelectionConfig> = {}, parentSessionID?: string) {
    this.client = client
    this.config = { ...DEFAULT_SEMANTIC_SELECTION_CONFIG, ...config }
    this.parentSessionID = parentSessionID
  }

  /**
   * Parent session model, mirrored from forkManager's forked-agent behaviour.
   * The memory agent declares no model, so a selection request without this pin
   * would silently run on the provider default instead of the session model.
   */
  private async resolveParentModel(): Promise<{ providerID: string; modelID: string } | undefined> {
    const parentSessionID = this.parentSessionID
    if (!parentSessionID) return undefined
    if (this.parentModel) return this.parentModel
    try {
      const result = await this.client.session.get({ path: { id: parentSessionID } })
      if (result.error) {
        logger.warn('[SemanticSelection]', 'Parent model lookup failed; falling back to the agent/session default:', result.error)
        return undefined
      }
      this.parentModel = parentModelOf(result.data)
      return this.parentModel
    } catch (error) {
      logger.warn('[SemanticSelection]', 'Parent model lookup failed; falling back to the agent/session default:', error)
      return undefined
    }
  }

  async select(query: string, manifest: string, limit: number): Promise<SelectionResult[]> {
    const prompt = SELECTION_PROMPT_TEMPLATE
      .replace('{{query}}', query)
      .replace('{{manifest}}', manifest)
      .replace('{{limit}}', String(limit))

    let childSessionID: string | undefined

    try {
      childSessionID = await this.forkSession()
      if (!childSessionID) {
        logger.warn('[SemanticSelection]', 'Fork failed')
        throw new Error('Fork failed')
      }

      registerForkSession(childSessionID)

      const result = await this.sendPrompt(childSessionID, prompt, await this.resolveParentModel())
      const parsed = this.parseSelectionResult(result)

      return parsed
    } catch (error) {
      logger.warn('[SemanticSelection]', 'Selection error:', error)
      throw error
    } finally {
      if (childSessionID) {
        unregisterForkSession(childSessionID)
        await this.cleanupSession(childSessionID)
      }
    }
  }

  private async forkSession(): Promise<string | undefined> {
    if (!this.parentSessionID) {
      logger.warn('[SemanticSelection]', 'No parent session ID for fork')
      return undefined
    }

    if (!(await this.parentSessionAvailable())) return undefined

    return this.createAndVerifySession()
  }

  private async parentSessionAvailable(): Promise<boolean> {
    const parentSessionID = this.parentSessionID
    if (!parentSessionID) return false

    try {
      const checkResult = await this.client.session.get({ path: { id: parentSessionID } })
      if (checkResult.error) return this.handleParentCheckError(checkResult.error, parentSessionID, false)
      this.parentModel = parentModelOf(checkResult.data)
      return true
    } catch (error) {
      return this.handleParentCheckError(error, parentSessionID, true)
    }
  }

  private handleParentCheckError(error: unknown, parentSessionID: string, isCatch: boolean): boolean {
    if (isNotFoundError(error)) {
      const label = isCatch
        ? 'Parent session not found (catch), cannot fork:'
        : 'Parent session not found, cannot fork:'
      logger.warn('[SemanticSelection]', label, parentSessionID)
      return false
    }
    if (!isCatch) {
      logger.warn('[SemanticSelection]', 'Parent session check error:', error)
    }
    return true
  }

  private async createAndVerifySession(): Promise<string | undefined> {
    try {
      // Use session.create (not session.fork) — semantic selection only needs
      // the query and manifest (already in the prompt), not the parent's
      // conversation history. session.create avoids FK constraint races with
      // the parent session's ongoing DB writes (cleanup, streaming parts, etc).
      //
      // The session is marked as background work so clients do not raise a
      // "session done" notification when this internal prompt finishes.
      const result = await (this.client.session.create as unknown as CreateBackgroundSession)({
        body: {
          title: 'semantic-selection',
          metadata: backgroundAgentMetadata('semantic-selection'),
        },
      })

      if (result.error) {
        if (isNotFoundError(result.error)) {
          logger.warn('[SemanticSelection]', 'Fork target session not found:', this.parentSessionID)
        } else {
          logger.warn('[SemanticSelection]', 'Fork error:', result.error)
        }
        return undefined
      }

      const forkedID = result.data?.id
      if (!forkedID) {
        logger.warn('[SemanticSelection]', 'Fork returned no session ID')
        return undefined
      }

      await new Promise(resolve => setTimeout(resolve, 300))
      const verifyResult = await this.client.session.get({ path: { id: forkedID } })
      if (verifyResult.error || !verifyResult.data) {
        await new Promise(resolve => setTimeout(resolve, 500))
        const retryResult = await this.client.session.get({ path: { id: forkedID } })
        if (retryResult.error || !retryResult.data) {
          logger.warn('[SemanticSelection]', 'Forked session verification failed:', verifyResult.error)
          // Clean up the leaked forked session
          try { await this.client.session.delete({ path: { id: forkedID } }) } catch (e) { logger.warn('[SemanticSelection]', 'Session cleanup failed:', e instanceof Error ? e.message : String(e)); }
          return undefined
        }
      }

      logger.info('[SemanticSelection]', 'Forked session verified:', forkedID)
      return forkedID
    } catch (error) {
      if (isNotFoundError(error)) {
        logger.warn('[SemanticSelection]', 'Fork NotFoundError:', this.parentSessionID)
      } else {
        logger.warn('[SemanticSelection]', 'Fork exception:', error)
      }
      return undefined
    }
  }

  private async sendPrompt(
    sessionID: string,
    prompt: string,
    model?: { providerID: string; modelID: string },
  ): Promise<string> {
    const timeoutMs = this.config.timeoutMs

    const resultPromise = this.client.session.prompt({
      path: { id: sessionID },
      body: {
        parts: [{ type: 'text', text: prompt }],
        // Reserved internal identity; the gateway reads it from x-deveco-agent.
        agent: MEMORY_AGENT,
        // Pin the parent session model: the memory agent declares no model, so
        // without this the selection would fall back to the provider default and
        // ignore the model the conversation actually runs on.
        ...(model ? { model } : {}),
        noReply: false,
      },
    })

    let timer: ReturnType<typeof setTimeout> | undefined
    const result = await Promise.race([
      resultPromise,
      new Promise<never>((_, reject) => {
        timer = setTimeout(() => reject(new Error('Semantic selection timeout')), timeoutMs)
      }),
    ])
    clearTimeout(timer)

    if (result.error) {
      throw new Error(`Prompt failed: ${JSON.stringify(result.error)}`)
    }

    const parts = (result.data?.parts || []) as Array<{ type: string; text?: string }>
    const textPart = parts.find(p => p.type === 'text' && p.text)

    if (textPart?.text) {
      return textPart.text
    }

    throw new Error('No text content in prompt response')
  }

  parseSelectionResult(rawOutput: string): SelectionResult[] {
    try {
      const jsonMatch = rawOutput.match(/\[[\s\S]*?\]/)
      if (!jsonMatch) {
        logger.warn('[SemanticSelection]', 'No JSON array found in output')
        return []
      }

      const parsed = JSON.parse(jsonMatch[0])

      if (!Array.isArray(parsed)) {
        logger.warn('[SemanticSelection]', 'Parsed result is not an array')
        return []
      }

      return parsed
        .filter((item: unknown): item is { name: string; relevance: number } =>
          typeof (item as Record<string, unknown>).name === 'string' &&
          typeof (item as Record<string, unknown>).relevance === 'number'
        )
        .map((item) => ({
          name: item.name,
          relevance: Math.min(Math.max(item.relevance, 0), 1),
        }))
    } catch (error) {
      logger.warn('[SemanticSelection]', 'Failed to parse selection result:', error)
      return []
    }
  }

  private async cleanupSession(sessionID: string): Promise<void> {
    try {
      await this.client.session.delete({ path: { id: sessionID } })
    } catch {
      // Ignore cleanup errors
    }
  }
}

export function buildSelectionPrompt(query: string, manifest: string, limit: number): string {
  return SELECTION_PROMPT_TEMPLATE
    .replace('{{query}}', query)
    .replace('{{manifest}}', manifest)
    .replace('{{limit}}', String(limit))
}