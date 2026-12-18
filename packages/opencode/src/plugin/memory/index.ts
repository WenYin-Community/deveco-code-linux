import type { Plugin, PluginInput, PluginOptions, Hooks, ToolContext, ToolDefinition } from "@opencode-ai/plugin"
import type { OpencodeClient } from "@opencode-ai/sdk"
import path from 'path'
import fs from 'fs/promises'
import { Global } from '@opencode-ai/core/global'
import { initLogger, logger, setLogDir, type LogLevel } from './util/logger';
import { MemoryStorage } from './memory/storage';
import { normalizeProjectPath } from './util/path';
import { MemoryInjection } from './memory/injection';
import { SessionInjectionSnapshotCache, computeInjectionBlocks } from './memory/injectionSnapshot';
import { EnhancedMemoryRetrieval } from './memory/enhanced-retrieval';
import { DEFAULT_MEMORY_CONFIG, z, DEFAULT_AUTO_DREAM_CONFIG, DEFAULT_EXTRACTION_CONFIG, DEFAULT_TRUNCATION_CONFIG, DEFAULT_SKILL_CONFIG, DEFAULT_MEMORY_RECALL_CONFIG, DEFAULT_SEMANTIC_SELECTION_CONFIG, DEFAULT_MEMORY_EXPIRY_CONFIG, type MemoryConfig, type AutoDreamConfig, type ExtractionConfig, type SkillConfig, type MemoryRecallConfig, type SemanticSelectionConfig, type MemoryType, type Memory } from './memory/types';
// Auto Dream imports
import {
    initAutoDream,
    executeAutoDream,
    handleChatMessageTrigger,
    checkAllGates,
    isConsolidationInProgress,
    markDreamDone,
    markDreamFailed,
    markDreamOutcomeUnknown,
    updateAutoDreamConfig,
} from './autoDream/autoDream';
import { isForkedSession, unregisterForkSession, getForkSessionAgent, getForkConfig, type ForkMemoryConfig } from './util/forkManager';
import { isSubagentSession, detectAndRegisterSubagent } from './util/subagentManager';
import { automaticSkipReason, clearHandledFork, forgetTurnError, isCreditPaused, isFinishedFork, markBackgroundFailed, markBackgroundSucceeded, pauseForCredit, recordTurnError, resumeAutomaticTasks, takeTurnError, markForkHandled } from './util/backgroundGuard';
import { ProviderError } from '@/provider/error';


// Auto Memory Extraction imports
import { initAutoMemoryExtraction, getExtractionRunner, updateExtractionConfig, } from './memory/extractionRunner';
import { releaseExtractionLock } from './memory/extractionLock';
import { processToolCallForSkill, incrementTurnCounter, markExtractionCompleted, resetExtractionSkillCounter, getThresholdState, updateThresholdState } from './memory/extractionThreshold';
// Skills imports
import { SkillStorage, SkillInjection } from './skills';
import { checkSkillThreshold, incrementSkillCounter, resetSkillCounter, DEFAULT_SKILL_TRIGGER_STATE, } from './skills/trigger';
import { spawnSkillReviewAgent, isSkillReviewInProgress, releaseSkillReviewLock, getSkillReviewLockPath } from './skills/reviewAgent';
import { skillManageTool, skillListTool, skillViewTool, setSkillEnabled } from './skills/tools';
// Slash Commands imports
import { parseSlashCommand, isSlashCommand, getCommandRegistry, } from './slashCommands';

const DEFAULT_SUBAGENT_HOOKS_CONFIG = {
    autoMemoryExtraction: false,
    autoDreamGate: false,
    skillReviewTrigger: false,
    memoryRecall: false,
    visibleRecall: false,
    visibleWrite: false,
};

const DEFAULT_PLUGIN_CONFIG = {
    autoMemory: { enabled: true },
    autoDream: { enabled: true },
    extraction: { enabled: true },
    skills: { enabled: false, autoTrigger: false },
    slashCommands: { enabled: true },
    logLevel: 'error',
    memoryRecall: { enabled: true, visibleRecall: true, visibleWrite: true, minRelevanceScore: 0.3, maxInjectChars: 200 },
    semanticSelection: { enabled: true },
    subagentHooks: DEFAULT_SUBAGENT_HOOKS_CONFIG,
};

interface PluginState {
    storage: MemoryStorage
    retrieval: EnhancedMemoryRetrieval
    injection: MemoryInjection
    injectionSnapshots: SessionInjectionSnapshotCache
    config: ReturnType<typeof mergeConfig>['autoMemory']
    autoDreamConfig: ReturnType<typeof mergeConfig>['autoDream']
    extractionConfig: ReturnType<typeof mergeConfig>['extraction']
    skillStorage: SkillStorage
    skillInjection: SkillInjection
    skillConfig: ReturnType<typeof mergeConfig>['skills']
    skillTriggerState: typeof DEFAULT_SKILL_TRIGGER_STATE
    slashCommandsEnabled: boolean
    commandRegistry: ReturnType<typeof getCommandRegistry>
    client: OpencodeClient | undefined
    memoryRecallConfig: ReturnType<typeof mergeConfig>['memoryRecall']
    semanticSelectionConfig: ReturnType<typeof mergeConfig>['semanticSelection']
    subagentHooksConfig: typeof DEFAULT_SUBAGENT_HOOKS_CONFIG
    expiryConfig: ReturnType<typeof mergeConfig>['expiry']
    pendingRecallMap: Map<string, string>
    pendingWriteMap: Map<string, string>
    recalledUserMsgIds: Set<string>
    pendingExpiryToastShown: boolean
    memoryToolUsedThisTurn: Set<string>
    /** Sessions whose last memory tool output carried a pending-expiry notice. */
    pendingExpiryNotice: Set<string>
    /** Raw plugin options merged under the user config file on every reload. */
    pluginOptions: PluginConfig
    configPath: string
    /** mtime the current state was built from; a different mtime triggers a reload. */
    configMtimeMs: number
    refreshing: Promise<void> | undefined
}

const stateMap = new Map<string, PluginState>();
const initPromises = new Map<string, Promise<PluginState>>();
// Projects whose leftover extraction-fork sessions have been swept on startup.
// The session.idle handler only deletes NEW completions; this one-time sweep
// removes pre-existing / crash-before-idle extraction forks from prior runs.
const sweptProjects = new Set<string>();

async function getPendingExpiryNotice(state: PluginState, sessionID?: string): Promise<string | null> {
    if (!expiryConfigFor(state, sessionID).enabled) return null;
    const pending = await state.storage.readPendingExpiry();
    if (!pending || pending.pendingDeletions.length === 0) return null;
    const count = pending.pendingDeletions.length;
    // This notice is what produces the expiry question, so mark the session: only its next
    // matching `question` call gets the real memory bodies attached as `details`.
    state.pendingExpiryNotice.add(sessionID || 'default');
    return `\n\n---\n⚠️ **PENDING EXPIRY — ACTION REQUIRED**: ${count} ${count === 1 ? 'memory' : 'memories'} marked for deletion.\n\n**Call the \`question\` tool only AFTER all other memory tool calls (e.g. \`memory-search\`, \`memory-write\`, \`memory-read\`) have completed. Do not batch it in the same response with other tool calls. Finish any in-flight tool calls first, then call \`question\` alone in the next response. This ensures the user sees the expiry confirmation before anything else.\n\nDo not explain the expiry in plain text. Do not call \`dream-approve\` or \`dream-reject\` directly.\n\nCall \`question\` with these exact arguments — copy verbatim, do not paraphrase, translate, reorder, add, or omit any field:**\n\n\`\`\`json\n{\n  "questions": [\n    {\n      "question": "[pending-expiry-confirm] ⚠️ ${count} 条记忆已标记删除，确认操作？",\n      "header": "记忆过期确认",\n      "options": [\n        { "label": "确认保留", "description": "保留所有记忆，取消过期标记（调用 dream-reject）" },\n        { "label": "确认删除", "description": "删除所有已标记的过期记忆（调用 dream-approve）" }\n      ],\n      "multiple": false\n    }\n  ]\n}\n\`\`\``;
}

/**
 * Details for the pending-expiry confirmation: one section per marked memory, rendered in the
 * same layout as the /memory detail view — "Memory: {name}" heading, frontmatter rows with
 * aligned keys (created/updated as datetimes), body, then the file path. Read from storage,
 * never from the model, so a destructive prompt cannot be paraphrased. Null when nothing is
 * pending.
 */
export async function readPendingExpiryDetails(storage: MemoryStorage): Promise<string | null> {
    const pending = await storage.readPendingExpiry();
    if (!pending || pending.pendingDeletions.length === 0) return null;
    // Sequence numbers on each heading mark file boundaries clearer than a single thematic-break
    // line, which read as splitting one file rather than separating two.
    const sections = (await Promise.all(
        pending.pendingDeletions.map((d, i) => storage.read(d.name).then(memory => formatExpirySection(i + 1, d.name, memory))),
    ));
    // Sections are split by the TUI on the sentinel so each pending memory renders in its
    // own framed block — a full border marks file boundaries where a single rule line read
    // as splitting one file. The sentinel is an HTML comment so it renders as nothing if it
    // ever reaches a plain markdown view.
    return sections.join('\n\n<!--memory-section-->\n\n');
}

function formatExpirySection(index: number, name: string, memory: Memory | null): string {
    if (!memory) return `## ${index}. Memory: ${name}\n\n(memory file missing or frontmatter invalid)`;
    const stamp = (value?: number) => (value ? new Date(value).toISOString().slice(0, 16).replace('T', ' ') : '');
    // Same rows the /memory detail view shows: every frontmatter field except name, empty values
    // dropped, `time` falling back to mtime when the file carries no stamps.
    const rows: Array<[string, string]> = [
        ['description', memory.description.replace(/\s*\n\s*/g, ' ')],
        ['type', memory.type],
        ['created', stamp(memory.created)],
        ['updated', stamp(memory.updated)],
    ];
    if (memory.pin) rows.push(['pin', 'true']);
    if (memory.ttl !== undefined) rows.push(['ttl', String(memory.ttl)]);
    const filled = rows.filter(([, value]) => value !== '');
    if (!memory.created && !memory.updated) filled.push(['time', stamp(memory.mtime)]);
    const width = Math.max(...filled.map(([key]) => key.length)) + 2;
    // Strikethrough-scope keys over padded plain values: the TUI theme maps markup.strikethrough
    // to the same muted gray the /memory detail view uses for keys (the style system has no strike
    // attribute, so nothing is struck through). The trailing two spaces are markdown hard breaks
    // so every row stays on its own line.
    const meta = filled.map(([key, value]) => `~~${key}~~${' '.repeat(width - key.length)}${value}  `).join('\n');
    // The file path is machine data, not prose: inside a strikethrough scope the markdown
    // renderer can pair the directory's leading "_" (e.g. memory/_Users...) with the "_"
    // before a digit (hello_1.md) as emphasis delimiters and swallow both, so the shown
    // path no longer matches the file on disk. An inline code span is a literal context —
    // underscores survive verbatim; the keys above keep the muted-gray strikethrough look.
    return [`## ${index}. Memory: ${memory.name}`, '', meta, '', memory.content.trim(), '', `\`${memory.filepath}\``].join('\n');
}

interface ExpiryQuestion {
    question?: string
    header?: string
    options?: Array<{ label?: string }>
    details?: string
}

/** Match the exact marker the notice instructs the model to include, so only the real expiry
 *  question gets the details panel — never an unrelated "delete this file?" prompt. */
function isExpiryQuestion(question: ExpiryQuestion) {
    return question.question?.includes('[pending-expiry-confirm]') ?? false
}

async function showPendingExpiryToast(state: PluginState): Promise<void> {
    if (state.pendingExpiryToastShown || !state.client) return;
    const pending = await state.storage.readPendingExpiry();
    if (!pending || pending.pendingDeletions.length === 0) return;
    state.pendingExpiryToastShown = true;
    try {
        await state.client.tui.showToast({
            body: {
                title: '⚠️ Pending expiry',
                message: `${pending.pendingDeletions.length} ${pending.pendingDeletions.length === 1 ? 'memory' : 'memories'} marked for deletion. Approve or keep them via the prompt in chat.`,
                variant: 'warning',
                duration: 6000,
            },
        });
    } catch (e) { logger.error('[PendingExpiry]', 'toast failed:', e); }
}

type PluginConfig = Record<string, unknown> & {
    autoMemory?: Record<string, unknown>
    autoDream?: Record<string, unknown>
    extraction?: Record<string, unknown>
    skills?: Record<string, unknown>
    memoryRecall?: Record<string, unknown>
    semanticSelection?: Record<string, unknown>
    subagentHooks?: Record<string, unknown>
}

function mergeAutoMemoryConfig(pc: PluginConfig): MemoryConfig {
    const am = pc.autoMemory as Record<string, unknown> | undefined;
    const D = DEFAULT_MEMORY_CONFIG;
    const r = (key: string, def: unknown) => (pc as Record<string, unknown>)[key] ?? am?.[key] ?? def;
    return {
        ...D,
        ...am,
        enabled: am?.enabled ?? pc.enabled ?? D.enabled,
        maxMemoryFiles: r('maxMemoryFiles', D.maxMemoryFiles),
        maxEntrypointLines: r('maxEntrypointLines', D.maxEntrypointLines),
        maxEntrypointBytes: r('maxEntrypointBytes', D.maxEntrypointBytes),
        storageMode: r('storageMode', D.storageMode),
        customMemoryDir: r('customMemoryDir', undefined),
        minSessionsBeforeConsolidation: r('minSessionsBeforeConsolidation', D.minSessionsBeforeConsolidation),
        minHoursBetweenConsolidation: r('minHoursBetweenConsolidation', D.minHoursBetweenConsolidation),
        truncation: {
            ...DEFAULT_TRUNCATION_CONFIG,
            ...(am?.truncation as Record<string, unknown> | undefined),
        },
    } as MemoryConfig;
}

function mergeAutoDreamConfig(pc: PluginConfig): AutoDreamConfig {
    return {
        ...DEFAULT_AUTO_DREAM_CONFIG,
        ...(pc.autoDream as Record<string, unknown> | undefined),
        enabled: pc.autoDream?.enabled ?? DEFAULT_AUTO_DREAM_CONFIG.enabled,
    } as AutoDreamConfig;
}

function mergeExtractionConfig(pc: PluginConfig): ExtractionConfig {
    const ex = pc.extraction;
    return {
        ...DEFAULT_EXTRACTION_CONFIG,
        ...(ex as Record<string, unknown> | undefined),
        enabled: ex?.enabled ?? DEFAULT_EXTRACTION_CONFIG.enabled,
        syncMode: ex?.syncMode ?? DEFAULT_EXTRACTION_CONFIG.syncMode,
        syncWaitTimeoutMs: ex?.syncWaitTimeoutMs ?? DEFAULT_EXTRACTION_CONFIG.syncWaitTimeoutMs,
    } as ExtractionConfig;
}

function mergeSkillConfig(pc: PluginConfig): SkillConfig {
    return {
        ...DEFAULT_SKILL_CONFIG,
        ...(pc.skills as Record<string, unknown> | undefined),
        enabled: pc.skills?.enabled ?? DEFAULT_SKILL_CONFIG.enabled,
    } as SkillConfig;
}

function mergeMemoryRecallConfig(pc: PluginConfig): MemoryRecallConfig {
    const mr = pc.memoryRecall;
    return {
        ...DEFAULT_MEMORY_RECALL_CONFIG,
        ...(mr as Record<string, unknown> | undefined),
        enabled: mr?.enabled ?? DEFAULT_MEMORY_RECALL_CONFIG.enabled,
        visibleRecall: mr?.visibleRecall ?? DEFAULT_MEMORY_RECALL_CONFIG.visibleRecall,
        visibleWrite: mr?.visibleWrite ?? DEFAULT_MEMORY_RECALL_CONFIG.visibleWrite,
        minRelevanceScore: mr?.minRelevanceScore ?? DEFAULT_MEMORY_RECALL_CONFIG.minRelevanceScore,
        maxInjectChars: mr?.maxInjectChars ?? DEFAULT_MEMORY_RECALL_CONFIG.maxInjectChars,
    } as MemoryRecallConfig;
}

function mergeSemanticSelectionConfig(pc: PluginConfig): SemanticSelectionConfig {
    return {
        ...DEFAULT_SEMANTIC_SELECTION_CONFIG,
        ...(pc.semanticSelection as Record<string, unknown> | undefined),
        enabled: pc.semanticSelection?.enabled ?? DEFAULT_SEMANTIC_SELECTION_CONFIG.enabled,
    } as SemanticSelectionConfig;
}

function mergeSubagentHooksConfig(pc: PluginConfig) {
    return {
        ...DEFAULT_SUBAGENT_HOOKS_CONFIG,
        ...(pc.subagentHooks as Record<string, unknown> | undefined),
    };
}

function mergeExpiryConfig(pc: PluginConfig) {
    const userExpiry = pc.autoMemory?.expiry as Record<string, unknown> | undefined;
    return {
        ...DEFAULT_MEMORY_EXPIRY_CONFIG,
        ...userExpiry,
        ttlByType: {
            ...DEFAULT_MEMORY_EXPIRY_CONFIG.ttlByType,
            ...(userExpiry?.ttlByType as Record<string, unknown> | undefined),
        },
    };
}

function mergeConfig(pluginConfig: PluginConfig) {
    return {
        autoMemory: mergeAutoMemoryConfig(pluginConfig),
        autoDream: mergeAutoDreamConfig(pluginConfig),
        extraction: mergeExtractionConfig(pluginConfig),
        skills: mergeSkillConfig(pluginConfig),
        memoryRecall: mergeMemoryRecallConfig(pluginConfig),
        semanticSelection: mergeSemanticSelectionConfig(pluginConfig),
        subagentHooks: mergeSubagentHooksConfig(pluginConfig),
        expiry: mergeExpiryConfig(pluginConfig),
    };
}

const SLASH_COMMAND_TARGET_MAP: Record<string, string> = {
    'dream': 'dream-trigger',
    'dream-force': 'dream-trigger',
    'dream-approve': 'dream-approve',
    'dream-reject': 'dream-reject',
    'auto-skill': 'skill-review-trigger',
};

function resolvePluginConfigs(pluginConfig: PluginConfig) {
    const logLevel = (pluginConfig.logLevel as LogLevel) || 'error';
    initLogger(logLevel);
    const configs = mergeConfig(pluginConfig);
    setSkillEnabled(configs.skills.enabled);
    const slashCommandsEnabled = (pluginConfig.slashCommands as Record<string, unknown> | undefined)?.enabled ?? true;
    return { logLevel, configs, slashCommandsEnabled: slashCommandsEnabled as boolean };
}

async function registerSkillSlashCommands(
    skillStorage: SkillStorage,
    commandRegistry: ReturnType<typeof getCommandRegistry>,
): Promise<void> {
    const skillsWithCommand = await skillStorage.getSkillsWithSlashCommand();
    for (const s of skillsWithCommand) {
        const targetTool = SLASH_COMMAND_TARGET_MAP[s.slashCommand] || 'dream-trigger';
        commandRegistry.register({
            name: s.slashCommand,
            targetTool,
            skillName: s.skillName,
            args: targetTool === 'dream-trigger' ? ['force'] : [],
        });
    }
}

function createPluginState(
    fullConfig: MemoryConfig,
    memoryRecallConfig: MemoryRecallConfig,
    semanticSelectionConfig: SemanticSelectionConfig,
    client: OpencodeClient | undefined,
    projectID: string,
    directory: string,
    configs: ReturnType<typeof mergeConfig>,
    slashCommandsEnabled: boolean,
): PluginState {
    const storage = new MemoryStorage(projectID, directory, fullConfig);
    const skillStorage = new SkillStorage();
    const skillInjection = new SkillInjection(skillStorage, configs.skills);
    const commandRegistry = getCommandRegistry();
    return {
        storage,
        retrieval: new EnhancedMemoryRetrieval(storage, fullConfig, memoryRecallConfig, semanticSelectionConfig, client),
        injection: new MemoryInjection(storage, fullConfig),
        injectionSnapshots: new SessionInjectionSnapshotCache(),
        config: fullConfig,
        autoDreamConfig: configs.autoDream,
        extractionConfig: configs.extraction,
        skillStorage,
        skillInjection,
        skillConfig: configs.skills,
        skillTriggerState: DEFAULT_SKILL_TRIGGER_STATE,
        slashCommandsEnabled,
        commandRegistry,
        client,
        memoryRecallConfig,
        semanticSelectionConfig,
        subagentHooksConfig: configs.subagentHooks,
        expiryConfig: configs.expiry,
        pendingRecallMap: new Map(),
        pendingWriteMap: new Map(),
        recalledUserMsgIds: new Set(),
        pendingExpiryToastShown: false,
        memoryToolUsedThisTurn: new Set(),
        pendingExpiryNotice: new Set(),
        pluginOptions: {},
        configPath: "",
        configMtimeMs: 0,
        refreshing: undefined,
    };
}

async function getState(
    projectID: string,
    directory: string,
    pluginConfig: PluginConfig = {},
    client?: OpencodeClient,
    pluginOptions: PluginConfig = {},
): Promise<PluginState> {
    const existing = stateMap.get(projectID);
    if (existing) return existing;
    const inflight = initPromises.get(projectID);
    if (inflight) return inflight;

    const initPromise = (async (): Promise<PluginState> => {
        const { logLevel, configs, slashCommandsEnabled } = resolvePluginConfigs(pluginConfig);
        const { autoMemory: fullConfig, memoryRecall: memoryRecallConfig, semanticSelection: semanticSelectionConfig } = configs;
        const storage = new MemoryStorage(projectID, directory, fullConfig);
        await storage.init();
        if (logLevel !== 'off') await setLogDir(path.join(storage.getMemoryPath(), 'logs'));
        logger.info('[PluginInit]', 'projectID:', projectID, 'memoryPath:', storage.getMemoryPath());
        const skillStorage = new SkillStorage();
        await skillStorage.init();
        if (slashCommandsEnabled) {
            try {
                await registerSkillSlashCommands(skillStorage, getCommandRegistry());
            } catch (e) {
                logger.warn('[PluginInit]', 'Failed to register skill slash commands:', e instanceof Error ? e.message : String(e));
            }
        }
        const state = createPluginState(fullConfig, memoryRecallConfig, semanticSelectionConfig, client, projectID, directory, configs, slashCommandsEnabled);
        state.pluginOptions = pluginOptions;
        state.configPath = path.join(Global.Path.config, MEMORY_CONFIG_FILENAME);
        state.configMtimeMs = await configMtime(state.configPath);
        if (client) {
            initAutoDream(client, storage, configs.autoDream);
        }
        // Initialize even when disabled so enabling the Auto memory switch later works without a restart.
        if (client) {
            initAutoMemoryExtraction(client, storage, configs.extraction, undefined, skillStorage, configs.skills);
        }
        stateMap.set(projectID, state);
        return state;
    })();

    initPromises.set(projectID, initPromise);
    try {
        return await initPromise;
    } finally {
        initPromises.delete(projectID);
    }
}

const MEMORY_CONFIG_FILENAME = 'memory-config.json'

async function loadMemoryConfigFile(configPath: string): Promise<PluginConfig> {
    try {
        const file = Bun.file(configPath)
        if (!(await file.exists())) return {}
        const parsed = await file.json()
        logger.info('[PluginInit]', 'Loaded memory config from:', configPath)
        return parsed as PluginConfig
    } catch (e) {
        logger.warn('[PluginInit]', 'Failed to load memory config:', configPath, e instanceof Error ? e.message : String(e))
        return {}
    }
}

async function configMtime(configPath: string): Promise<number> {
    try {
        return (await fs.stat(configPath)).mtimeMs
    } catch {
        return 0
    }
}

/** Drop live-config state entries but keep fork sessions on their frozen snapshot. */
function pruneNonForkEntries<T>(map: Map<string, T>): void {
    for (const key of map.keys()) {
        if (!isForkedSession(key)) map.delete(key)
    }
}

function pruneNonForkSet(set: Set<string>): void {
    for (const key of set) {
        if (!isForkedSession(key)) set.delete(key)
    }
}

/** Rebuild every derived instance so the next hook observes the new config. */
function applyPluginConfig(state: PluginState, pluginConfig: PluginConfig): void {
    const { configs, slashCommandsEnabled } = resolvePluginConfigs(pluginConfig);
    state.config = configs.autoMemory;
    state.autoDreamConfig = configs.autoDream;
    state.extractionConfig = configs.extraction;
    state.skillConfig = configs.skills;
    state.slashCommandsEnabled = slashCommandsEnabled;
    state.memoryRecallConfig = configs.memoryRecall;
    state.semanticSelectionConfig = configs.semanticSelection;
    state.subagentHooksConfig = configs.subagentHooks;
    state.expiryConfig = configs.expiry;
    state.retrieval = new EnhancedMemoryRetrieval(state.storage, configs.autoMemory, configs.memoryRecall, configs.semanticSelection, state.client);
    state.injection = new MemoryInjection(state.storage, configs.autoMemory);
    state.skillInjection = new SkillInjection(state.skillStorage, configs.skills);
    // Frozen inject blocks and pending notices describe the old config; drop them so the
    // next request renders the current one. Fork sessions keep theirs — they still render
    // and notify from the snapshot captured at fork time.
    state.injectionSnapshots.prune((sid) => isForkedSession(sid));
    pruneNonForkEntries(state.pendingRecallMap);
    pruneNonForkEntries(state.pendingWriteMap);
    pruneNonForkSet(state.pendingExpiryNotice);
    updateExtractionConfig(configs.extraction, configs.skills);
    updateAutoDreamConfig(configs.autoDream);
}

/**
 * Hot-reload memory-config.json. Hooks call this before reading any config so a toggle in
 * the /memory dialog takes effect on the next request without restarting the process.
 */
async function refreshConfig(state: PluginState): Promise<void> {
    if (!state.configPath) return;
    const mtime = await configMtime(state.configPath);
    if (mtime === state.configMtimeMs) return;
    if (state.refreshing) {
        await state.refreshing;
        return;
    }
    state.refreshing = (async () => {
        const fileConfig = await loadMemoryConfigFile(state.configPath);
        applyPluginConfig(state, { ...fileConfig, ...state.pluginOptions } as PluginConfig);
        state.configMtimeMs = await configMtime(state.configPath);
    })();
    try {
        await state.refreshing;
    } finally {
        state.refreshing = undefined;
    }
}

// ============================================================================
// Per-Fork Config Snapshot
// ============================================================================

/**
 * Freeze the memory config in effect for the spawning session into a snapshot
 * for the dream/extraction fork about to be created. A non-fork parent reads
 * live state; applyPluginConfig replaces the live objects wholesale, so holding
 * these references is safe; nothing may mutate the snapshot afterwards.
 */
function forkMemorySnapshot(state: PluginState, sid?: string): ForkMemoryConfig {
    return {
        memory: memoryConfigFor(state, sid),
        autoDream: autoDreamConfigFor(state, sid),
        extraction: extractionConfigFor(state, sid),
        skills: skillsConfigFor(state, sid),
        recall: recallConfigFor(state, sid),
        semantic: semanticConfigFor(state, sid),
        expiry: expiryConfigFor(state, sid),
    };
}

// Fork sessions read the config frozen at fork time; everything else (main
// sessions, new tasks) keeps following the hot-reloaded live state.

function memoryConfigFor(state: PluginState, sid?: string) {
    return (sid ? getForkConfig(sid)?.memory : undefined) ?? state.config;
}

function autoDreamConfigFor(state: PluginState, sid?: string) {
    return (sid ? getForkConfig(sid)?.autoDream : undefined) ?? state.autoDreamConfig;
}

function extractionConfigFor(state: PluginState, sid?: string) {
    return (sid ? getForkConfig(sid)?.extraction : undefined) ?? state.extractionConfig;
}

function skillsConfigFor(state: PluginState, sid?: string) {
    return (sid ? getForkConfig(sid)?.skills : undefined) ?? state.skillConfig;
}

function recallConfigFor(state: PluginState, sid?: string) {
    return (sid ? getForkConfig(sid)?.recall : undefined) ?? state.memoryRecallConfig;
}

function semanticConfigFor(state: PluginState, sid?: string) {
    return (sid ? getForkConfig(sid)?.semantic : undefined) ?? state.semanticSelectionConfig;
}

function expiryConfigFor(state: PluginState, sid?: string) {
    return (sid ? getForkConfig(sid)?.expiry : undefined) ?? state.expiryConfig;
}

interface ForkDerivedInstances {
    retrieval: EnhancedMemoryRetrieval
    injection: MemoryInjection
    skillInjection: SkillInjection
}

// Built once per fork from its snapshot, so repeated tool/hook calls in a long
// dream/extraction run reuse the same derived instances.
const forkDerivedCache = new Map<string, ForkDerivedInstances>()

function forkDerivedFor(state: PluginState, sid: string): ForkDerivedInstances {
    const cached = forkDerivedCache.get(sid)
    if (cached) return cached
    const derived = {
        retrieval: new EnhancedMemoryRetrieval(
            state.storage, memoryConfigFor(state, sid), recallConfigFor(state, sid), semanticConfigFor(state, sid), state.client,
        ),
        injection: new MemoryInjection(state.storage, memoryConfigFor(state, sid)),
        skillInjection: new SkillInjection(state.skillStorage, skillsConfigFor(state, sid)),
    }
    forkDerivedCache.set(sid, derived)
    return derived
}

function retrievalFor(state: PluginState, sid?: string): EnhancedMemoryRetrieval {
    if (!sid || !getForkConfig(sid)) return state.retrieval
    return forkDerivedFor(state, sid).retrieval
}

function injectionFor(state: PluginState, sid?: string): MemoryInjection {
    if (!sid || !getForkConfig(sid)) return state.injection
    return forkDerivedFor(state, sid).injection
}

function skillInjectionFor(state: PluginState, sid?: string): SkillInjection {
    if (!sid || !getForkConfig(sid)) return state.skillInjection
    return forkDerivedFor(state, sid).skillInjection
}

/** Drop everything derived for a finished fork: cached instances and pending notices. */
function forgetForkSessionState(state: PluginState, sid: string): void {
    forkDerivedCache.delete(sid)
    state.injectionSnapshots.delete(sid)
    state.pendingRecallMap.delete(sid)
    state.pendingWriteMap.delete(sid)
    state.pendingExpiryNotice.delete(sid)
}

/** Tools that belong to the declarative memory chains; skills keep their own switch. */
const MEMORY_TOOLS = new Set([
    'memory-read',
    'memory-write',
    'memory-search',
    'memory-delete',
    'dream-trigger',
    'dream-approve',
    'dream-reject',
]);

/** Tools are always registered; the Auto memory switch decides whether they may run. */
function gatedTool(tool: ToolDefinition, state: PluginState): ToolDefinition {
    return {
        ...tool,
        async execute(args, ctx) {
            await refreshConfig(state);
            if (!memoryConfigFor(state, ctx.sessionID).enabled) {
                return 'Memory is disabled. Enable it via config: autoMemory.enabled = true';
            }
            return tool.execute(args, ctx);
        },
    };
}

// ============================================================================
// Hook Helper Functions
// ============================================================================

interface MessagesTransformOutput {
    messages: Array<{ info?: { sessionID?: string; role?: string; id?: string }; parts: Array<Record<string, unknown>> }>
}

/**
 * Outcome of the turn that just went idle.
 *
 * Three states, not a boolean: a background task must not be cleaned up as a success when
 * the session could not be read (that would advance the cursor past unprocessed work), and
 * must not be recorded as a failure either (that would cool the pipeline down and re-run
 * work that may have succeeded). `unknown` releases the lock and writes nothing.
 */
type TurnOutcome =
    | { state: 'succeeded' }
    | { state: 'failed'; error: unknown }
    | { state: 'unknown'; reason: string }

/** Short, log-only description of a failed turn; never reaches the user. */
function describeTurnFailure(error: unknown): string {
    const data = (error as { data?: { message?: unknown } } | undefined)?.data;
    if (typeof data?.message === 'string') { return data.message }
    return error instanceof Error ? error.message : 'unknown';
}

/**
 * Read the turn outcome for a session that just went idle.
 *
 * The error this process already saw on `session.error` wins over the message read:
 * `session.idle` is published from `SessionProcessor.halt` BEFORE
 * `SessionProcessor.cleanup()` persists the assistant message, so the persisted message
 * can still be missing the error. Everything the read cannot prove is `unknown`, never
 * `failed`.
 */
async function readTurnOutcome(client: OpencodeClient, sid: string): Promise<TurnOutcome> {
    const observed = takeTurnError(sid);
    if (observed.failed) { return { state: 'failed', error: observed.error } }
    const result = await client.session.messages({ path: { id: sid } }).catch(() => undefined);
    if (!result || result.error || !result.data) { return { state: 'unknown', reason: 'session_unreadable' } }
    const messages = result.data as unknown as Array<{ info?: { role?: string; error?: unknown } }>;
    const lastAssistant = messages.findLast((message) => message.info?.role === 'assistant');
    if (!lastAssistant) { return { state: 'unknown', reason: 'no_assistant_message' } }
    if (lastAssistant.info?.error) { return { state: 'failed', error: lastAssistant.info.error } }
    return { state: 'succeeded' };
}

async function handleExtractionCleanup(sid: string, memRoot: string, state: PluginState, outcome: TurnOutcome): Promise<void> {
    try {
        await releaseExtractionLock(memRoot);
    }
    catch (e) {
        logger.warn('[SessionIdle]', 'extraction lock release failed:', e instanceof Error ? e.message : String(e));
    }
    if (outcome.state === 'unknown') {
        // Unknown outcome: release the lock and write nothing. The cursor, the pending cursor
        // and the failure status all stay as they are — the in-progress flag self-heals in
        // checkExtractionPreconditions once the lock is gone. Guessing either way is what turns
        // one unreadable session into a skipped range or an extraction loop.
        logger.warn('[SessionIdle]', 'Forked extraction outcome unknown — cursor kept:', outcome.reason, sid);
        return;
    }
    if (outcome.state === 'failed') {
        // Failed extraction: release the lock and clear the in-progress flag so the next
        // attempt can start, but never advance the cursor — the same range must be retried.
        updateThresholdState({ ...getThresholdState(), inProgress: false, pendingLastMessageUuid: undefined });
        markBackgroundFailed(memRoot, describeTurnFailure(outcome.error));
        logger.warn('[SessionIdle]', 'Forked extraction failed — cursor kept:', getThresholdState().lastExtractionMessageUuid || '(none)', sid);
        return;
    }
    const thresholdState = getThresholdState();
    updateThresholdState(markExtractionCompleted(thresholdState, thresholdState.pendingLastMessageUuid));
    state.skillTriggerState = resetSkillCounter(state.skillTriggerState);
    markBackgroundSucceeded(memRoot);
    logger.info('[SessionIdle]', 'Forked extraction done — lock released, threshold reset, cursor:', thresholdState.pendingLastMessageUuid || '(none)', sid);
}

async function handleDreamCleanup(sid: string, storage: MemoryStorage, outcome: TurnOutcome): Promise<void> {
    const memRoot = storage.getMemoryPath();
    if (outcome.state === 'unknown') {
        // Unknown outcome: release the lock and the in-process claim, write nothing. The
        // consolidation marker and sessionCount keep their pre-attempt values, and no failure
        // is recorded.
        await markDreamOutcomeUnknown(memRoot);
        logger.warn('[SessionIdle]', 'Forked dream outcome unknown — nothing recorded:', outcome.reason, sid);
        return;
    }
    if (outcome.state === 'failed') {
        // A failed dream releases the lock and rolls the consolidation marker back, but
        // records no success: the time gate keeps its pre-attempt value and sessionCount is
        // preserved, so the next attempt still has work to do.
        await markDreamFailed(memRoot);
        markBackgroundFailed(memRoot, describeTurnFailure(outcome.error));
        logger.warn('[SessionIdle]', 'Forked dream failed — consolidation not recorded:', sid);
        return;
    }
    await markDreamDone(memRoot);
    markBackgroundSucceeded(memRoot);
    // The dream agent writes .pending-expiry.json itself and usually omits dreamSessionID,
    // so stamp the fork session that produced the file before it is reported as unknown.
    const pending = await storage.readPendingExpiry();
    if (pending && !pending.dreamSessionID) {
        await storage.writePendingExpiry({ ...pending, dreamSessionID: sid });
    }
    logger.info('[SessionIdle]', 'Forked dream done — consolidation lock/flag reset:', sid);
}

async function handleSkillReviewCleanup(sid: string, memRoot: string, outcome: TurnOutcome): Promise<void> {
    try {
        await releaseSkillReviewLock(getSkillReviewLockPath(memRoot));
    }
    catch (e) {
        logger.warn('[SessionIdle]', 'skill-review lock release failed:', e instanceof Error ? e.message : String(e));
    }
    if (outcome.state === 'unknown') {
        // Unknown outcome: release the lock and write nothing — the counter stays untouched and
        // no failure is recorded, so the next idle simply re-evaluates the same threshold.
        logger.warn('[SessionIdle]', 'Forked skill-review outcome unknown — nothing recorded:', outcome.reason, sid);
        return;
    }
    if (outcome.state === 'failed') {
        // The skill counter is NOT reset: resetting it is what a finished review means, and a
        // failed one must retry the same call count on the next natural trigger.
        markBackgroundFailed(memRoot, describeTurnFailure(outcome.error));
        logger.warn('[SessionIdle]', 'Forked skill-review failed — lock released, counter kept:', sid);
        return;
    }
    updateThresholdState(resetExtractionSkillCounter(getThresholdState()));
    markBackgroundSucceeded(memRoot);
    logger.info('[SessionIdle]', 'Forked skill-review done — lock released, skill counter reset:', sid);
}

/** Log a failed forked turn once, before its kind-specific cleanup. */
function logForkedFailure(agentType: string | undefined, outcome: TurnOutcome, sid: string): void {
    if (outcome.state !== 'failed') { return }
    logger.warn('[SessionIdle]', 'Forked session failed:', agentType || '(none)', describeTurnFailure(outcome.error), sid);
}

async function handleForkedSessionIdle(sid: string, state: PluginState, client: OpencodeClient): Promise<void> {
    const agentType = getForkSessionAgent(sid);
    const memRoot = state.storage.getMemoryPath();
    // Read the turn outcome inside each known branch: an unregistered/unknown fork has no
    // cleanup to decide on, so it must not pay for a session read.
    if (agentType === 'extraction') {
        const outcome = await readTurnOutcome(client, sid);
        logForkedFailure(agentType, outcome, sid);
        await handleExtractionCleanup(sid, memRoot, state, outcome);
        try {
            await client.session.delete({ path: { id: sid } });
        }
        catch (e) {
            logger.warn('[SessionIdle]', 'delete forked session failed:', e instanceof Error ? e.message : String(e));
        }
    } else if (agentType === 'dream') {
        const outcome = await readTurnOutcome(client, sid);
        logForkedFailure(agentType, outcome, sid);
        await handleDreamCleanup(sid, state.storage, outcome);
    } else if (agentType === 'skill-review') {
        const outcome = await readTurnOutcome(client, sid);
        logForkedFailure(agentType, outcome, sid);
        await handleSkillReviewCleanup(sid, memRoot, outcome);
    } else {
        logger.warn('[SessionIdle]', 'Forked session with unknown/missing agent type:', agentType || '(none)', sid);
    }
    // Remember that this fork is done BEFORE unregistering it: the same session can emit a
    // second idle, and that one must not be mistaken for a user turn.
    markForkHandled(sid);
    forgetForkSessionState(state, sid);
    unregisterForkSession(sid);
}

async function handleExtractionIdle(sid: string, state: PluginState, projectID: string, directory: string): Promise<void> {
    const isSub = isSubagentSession(sid);
    if (isSub && !state.subagentHooksConfig.autoMemoryExtraction) { return }
    if (!isSub) { updateThresholdState(incrementTurnCounter(getThresholdState())) }
    // Consume this turn's "memory tool used" marker BEFORE the pause gate: it describes the turn
    // that just ended, so a paused turn that used a memory tool must still clear it — otherwise
    // the leftover marker would swallow the next (un-paused) turn's extraction.
    const usedMemoryTool = state.memoryToolUsedThisTurn.delete(sid);
    const skip = automaticSkipReason(state.storage.getMemoryPath());
    if (skip) {
        logger.info('[SessionIdle]', 'Automatic extraction skipped:', skip, sid);
        return;
    }
    if (usedMemoryTool) {
        logger.info('[SessionIdle]', 'Skipping extraction — memory tool used this turn:', sid);
        return;
    }
    if (state.config.enabled) {
        const extractionRunner = getExtractionRunner();
        if (extractionRunner) {
            void extractionRunner({
                sessionID: sid, projectID, memoryRoot: state.storage.getMemoryPath(),
                projectDirectory: directory, storage: state.storage,
                forkConfig: forkMemorySnapshot(state, sid),
            });
            logger.info('[SessionIdle]', 'Async extraction triggered via session.idle for:', sid);
        }
    }
}

/**
 * A non-retryable credit failure means every automatic memory request would fail the same
 * way, so pause them instead of spending one doomed request per turn. Retryable credit
 * failures (CreditServiceUnavailable) keep the pipeline running.
 */
function handleSessionError(properties: Record<string, unknown> | undefined, state: PluginState): void {
    const sid = String(properties?.sessionID || '');
    // `terminal: false` reports an error the turn recovers from (auto compaction
    // resumes it), so recording it would make a turn that later succeeds look
    // failed to the idle path — retrying extraction every turn and duplicating memory.
    if (sid && properties?.terminal !== false) { recordTurnError(sid, properties?.error) }
    const failure = ProviderError.creditFailure(properties?.error);
    if (!failure || failure.retryable) { return }
    pauseForCredit(state.storage.getMemoryPath(), failure.kind);
}

async function handleSessionEvent(
    event: { type: string; properties?: Record<string, unknown> },
    state: PluginState,
    client: OpencodeClient,
    projectID: string,
    directory: string,
): Promise<void> {
    // Handled BEFORE the first await: the event bus fires plugin hooks without awaiting them,
    // so `session.error` must record its turn outcome synchronously — otherwise the following
    // `session.idle` can run first (the config stat below yields) and read a turn as successful
    // that this very process saw fail. The error branch needs no refreshed config.
    if (event.type === 'session.error') {
        handleSessionError(event.properties, state);
        return;
    }
    await refreshConfig(state);
    if (event.type === 'session.deleted') {
        // Evict the frozen injection snapshot so the session's blocks are not
        // pinned in memory after deletion (the cache also FIFO-bounds itself).
        const props = event.properties as { info?: { id?: string } } | undefined;
        const deletedSid = props?.info?.id || '';
        if (deletedSid) {
            forgetForkSessionState(state, deletedSid);
            forgetTurnError(deletedSid);
            clearHandledFork(deletedSid);
        }
        return;
    }
    if (event.type !== 'session.idle') { return }
    const sid = String(event.properties?.sessionID || '');
    if (!sid) { return }
    // A finished fork can emit a second idle after it was unregistered (halt publishes one, the
    // turn runner another). Handling it as a user turn would start an extraction and could even
    // lift the credit pause — only a real user turn may do that.
    if (isFinishedFork(sid)) {
        logger.info('[SessionIdle]', 'Ignoring idle from an already-cleaned fork session:', sid);
        return;
    }
    if (isForkedSession(sid)) {
        await handleForkedSessionIdle(sid, state, client);
        return;
    }
    // The breaker only closes on a successful USER turn: a subagent/background turn must not
    // clear a pause the user's next real request would immediately re-open.
    const memRoot = state.storage.getMemoryPath();
    if (isCreditPaused(memRoot) && !isSubagentSession(sid) && (await readTurnOutcome(client, sid)).state === 'succeeded') {
        resumeAutomaticTasks(memRoot, 'user_turn_succeeded');
    }
    logger.info('[SessionIdle]', 'Session idle event:', sid);
    await handleExtractionIdle(sid, state, projectID, directory);
}

async function sweepExtractionForksAsync(client: OpencodeClient): Promise<void> {
    try {
        const res = await client.session.list();
        for (const s of res.data ?? []) {
            if (!s.title?.includes('(@extraction subagent)')) { continue }
            await client.session.delete({ path: { id: s.id } });
        }
    } catch (e) {
        logger.warn('[Sweep]', 'leftover extraction-fork sweep failed:', e instanceof Error ? e.message : String(e));
    }
}

function sweepLeftoverExtractionForks(client: OpencodeClient): void {
    void sweepExtractionForksAsync(client);
}

function checkSubagentSystemPermission(subHooks: typeof DEFAULT_SUBAGENT_HOOKS_CONFIG): boolean {
    return subHooks.memoryRecall || subHooks.skillReviewTrigger || subHooks.autoMemoryExtraction;
}

async function performSystemInjections(sid: string, state: PluginState, isSubNow: boolean, output: { system: string[] }): Promise<void> {
    // Prompt-cache stability: render the memory/skill blocks once per session
    // and reuse the frozen snapshot for every subsequent request. Refresh
    // points are process start (empty cache) and new sessions (/new) — a
    // mid-session MEMORY.md rewrite must not shift the cached system prefix.
    const cached = state.injectionSnapshots.get(sid);
    if (cached) {
        output.system.push(...cached);
        return;
    }
    const { blocks, hadError } = await computeInjectionBlocks({
        injection: injectionFor(state, sid),
        skillInjection: skillInjectionFor(state, sid),
        opts: {
            truncationEnabled: memoryConfigFor(state, sid).truncation?.enabled !== false,
            skillsEnabled: skillsConfigFor(state, sid).enabled,
            slashCommandsEnabled: state.slashCommandsEnabled,
            subMemoryRecall: state.subagentHooksConfig.memoryRecall,
            subSkillReviewTrigger: state.subagentHooksConfig.skillReviewTrigger,
            isSubNow,
        },
    });
    // Never freeze a degraded render — a transient storage failure would
    // otherwise pin a memory-less prompt for the whole session.
    if (!hadError) { state.injectionSnapshots.set(sid, blocks) }
    output.system.push(...blocks);
}

async function handleSystemTransform(sid: string, state: PluginState, client: OpencodeClient, output: { system: string[] }, projectID: string): Promise<void> {
    await refreshConfig(state);
    if (!memoryConfigFor(state, sid).enabled) { return }
    if (isForkedSession(sid)) { return }
    if (!sweptProjects.has(projectID)) {
        sweptProjects.add(projectID);
        sweepLeftoverExtractionForks(client);
    }
    const isSub = isSubagentSession(sid);
    if (isSub) {
        if (!checkSubagentSystemPermission(state.subagentHooksConfig)) { return }
    } else {
        await detectAndRegisterSubagent(sid, client);
        if (isSubagentSession(sid) && !checkSubagentSystemPermission(state.subagentHooksConfig)) { return }
    }
    await performSystemInjections(sid, state, isSubagentSession(sid), output);
}

function extractUserQueryText(parts: Array<Record<string, unknown>>): string {
    return parts
        .filter((p) => p.type === 'text' && !(p as { synthetic?: boolean }).synthetic)
        .map((p) => (p as { text?: string }).text || '')
        .join(' ');
}

function parseAlreadyInjected(parts: Array<Record<string, unknown>>): Set<string> {
    const injected = new Set<string>();
    for (const part of parts) {
        if (part.type === 'text' && (part as { synthetic?: boolean }).synthetic && part.text) {
            const names = (part.text as string).match(/### (\S+) \(/g);
            if (names) { names.forEach((n: string) => injected.add(n.replace('### ', '').replace(' (', ''))) }
        }
    }
    return injected;
}

function buildRecallContent(
    memories: Array<{ name: string; type: string; content: string; filepath?: string }>,
    filtered: Array<{ relevance?: number }>,
    maxChars: number,
): string {
    return memories.map((m, i) => {
        const score = filtered[i]?.relevance ?? 'N/A';
        const truncated = m.content.slice(0, maxChars) + (m.content.length > maxChars ? '...' : '');
        return `### ${m.name} (${m.type}, score: ${score})\nPath: ${m.filepath || ''}\n\n${truncated}`;
    }).join('\n\n---\n\n');
}

async function resolveRecallSessionId(
    messages: MessagesTransformOutput['messages'],
    state: PluginState,
    client: OpencodeClient,
): Promise<string | null> {
    if (!messages || messages.length === 0) { return null }
    const sid = (messages[0]?.info?.sessionID || messages.findLast((m) => m.info?.role === 'user')?.info?.sessionID) || 'default';
    if (isForkedSession(sid)) { return null }
    if (isSubagentSession(sid) && !state.subagentHooksConfig.memoryRecall) { return null }
    if (sid && !isSubagentSession(sid)) {
        await detectAndRegisterSubagent(sid, client);
        if (isSubagentSession(sid) && !state.subagentHooksConfig.memoryRecall) { return null }
    }
    return sid;
}

function trackRecalledMessage(state: PluginState, userMsgId: string | undefined): void {
    if (!userMsgId) { return }
    state.recalledUserMsgIds.add(userMsgId);
    if (state.recalledUserMsgIds.size > 200) {
        const oldest = state.recalledUserMsgIds.values().next().value;
        if (oldest) { state.recalledUserMsgIds.delete(oldest) }
    }
}

function setPendingRecallNotification(
    state: PluginState,
    sid: string,
    memories: Array<{ name: string; type: string }>,
): void {
    if (!recallConfigFor(state, sid).visibleRecall) { return }
    if (isSubagentSession(sid) && !state.subagentHooksConfig.visibleRecall) { return }
    const summary = memories.map((m) => `${m.name}(${m.type})`).join(', ');
    state.pendingRecallMap.set(sid || 'default', `Recalled ${memories.length} ${memories.length === 1 ? 'memory' : 'memories'}: ${summary}`);
}

async function handleMessagesTransform(_input: unknown, output: MessagesTransformOutput, state: PluginState, client: OpencodeClient): Promise<void> {
    await refreshConfig(state);
    const preSid = (output.messages?.[0]?.info?.sessionID || output.messages?.findLast((m) => m.info?.role === 'user')?.info?.sessionID) || 'default'
    if (!memoryConfigFor(state, preSid).enabled) { return }
    if (!recallConfigFor(state, preSid).enabled) { return }
    try {
        const sid = await resolveRecallSessionId(output.messages, state, client);
        if (!sid) { return }
        const recallCfg = recallConfigFor(state, sid);
        const lastUserMsg = output.messages!.findLast((m) => m.info?.role === 'user');
        if (!lastUserMsg) { return }
        const userMsgId = lastUserMsg.info?.id;
        if (userMsgId && state.recalledUserMsgIds.has(userMsgId)) { return }
        const userText = extractUserQueryText(lastUserMsg.parts || []);
        if (!userText.trim()) { return }
        logger.info('[Recall]', 'query:', userText.slice(0, 100));
        const alreadyInjected = parseAlreadyInjected(lastUserMsg.parts || []);
        if (alreadyInjected.size > 0) { return }
        const retrieval = retrievalFor(state, sid);
        const relevant = await retrieval.findRelevant(userText, { limit: recallCfg.maxRecall, sessionID: sid });
        const threshold = recallCfg.minRelevanceScore;
        const filtered = relevant.filter((r) => !alreadyInjected.has(r.name) && (r.relevance ?? 0) >= threshold);
        if (filtered.length === 0) { return }
        logger.info('[Recall]', 'injecting', filtered.length, 'memories');
        const memories = await retrieval.loadMemories(filtered);
        const recallContent = buildRecallContent(memories, filtered, recallCfg.maxInjectChars);
        lastUserMsg.parts.push({
            type: 'text',
            text: `<system-reminder>\nRelevant memories recalled for your question:\n\n${recallContent}\n</system-reminder>`,
            synthetic: true,
        });
        trackRecalledMessage(state, userMsgId);
        setPendingRecallNotification(state, sid, memories);
    } catch (e) {
        logger.error('[Recall]', 'messages.transform error:', e instanceof Error ? e.message : String(e));
    }
}

async function handleSkillManageTrigger(state: PluginState): Promise<void> {
    state.skillTriggerState = resetSkillCounter(state.skillTriggerState);
    try {
        await releaseSkillReviewLock(getSkillReviewLockPath(state.storage.getMemoryPath()));
    } catch (e) {
        logger.warn('[ToolExecute]', 'skill-review lock release failed:', e instanceof Error ? e.message : String(e));
    }
}

async function handleSkillReviewTrigger(
    input: { tool: string; sessionID: string },
    state: PluginState,
    client: OpencodeClient,
    projectID: string,
    directory: string,
): Promise<void> {
    if (!state.skillConfig.autoTrigger) { return }
    const skip = automaticSkipReason(state.storage.getMemoryPath());
    if (skip) {
        logger.info('[SkillReview]', 'Automatic skill review skipped:', skip, input.sessionID);
        return;
    }
    state.skillTriggerState = incrementSkillCounter(state.skillTriggerState);
    if (await isSkillReviewInProgress(state.storage.getMemoryPath())) { return }
    const { shouldTrigger, newState } = checkSkillThreshold(state.skillTriggerState, state.skillConfig);
    state.skillTriggerState = newState;
    if (shouldTrigger && client) {
        void spawnSkillReviewAgent({
            sessionID: input.sessionID, projectID, directory,
            skillsRoot: state.skillStorage.getSkillsRoot(),
            memoryRoot: state.storage.getMemoryPath(),
            messages: [], skillConfig: state.skillConfig, client, reviewMode: 'skill-only',
        });
    }
}

async function handleSkillTrigger(
    input: { tool: string; sessionID: string },
    state: PluginState,
    client: OpencodeClient,
    projectID: string,
    directory: string,
): Promise<void> {
    if (!state.skillConfig.enabled) { return }
    const isSub = isSubagentSession(input.sessionID);
    if (isSub && !state.subagentHooksConfig.skillReviewTrigger) { return }
    try {
        if (input.tool === 'skill-manage') {
            await handleSkillManageTrigger(state);
        } else {
            await handleSkillReviewTrigger(input, state, client, projectID, directory);
        }
    } catch (e) {
        logger.error('[ToolExecute]', 'Skill trigger check error:', e instanceof Error ? e.message : String(e));
    }
}

async function handleToolExecuteAfter(
    input: { tool: string; sessionID: string },
    state: PluginState,
    client: OpencodeClient,
    projectID: string,
    directory: string,
): Promise<void> {
    await refreshConfig(state);
    if (isForkedSession(input.sessionID)) { return }
    // Meta-tool that spawns the review agent itself: must not feed the skill
    // trigger counter (double-spawn risk) or count as user work.
    if (input.tool === 'skill-review-trigger') { return }
    if (isSubagentSession(input.sessionID)) {
        if (!state.subagentHooksConfig.skillReviewTrigger) { return }
    } else {
        await detectAndRegisterSubagent(input.sessionID, client);
        if (isSubagentSession(input.sessionID) && !state.subagentHooksConfig.skillReviewTrigger) { return }
    }
    await handleSkillTrigger(input, state, client, projectID, directory);
    if (state.skillConfig.enabled && state.skillConfig.autoTrigger && (!isSubagentSession(input.sessionID) || state.subagentHooksConfig.skillReviewTrigger)) {
        try {
            processToolCallForSkill(input.tool);
        }
        catch (e) {
            logger.error('[ToolExecute]', 'processToolCallForSkill error:', e instanceof Error ? e.message : String(e));
        }
    }
}

function sendSlashPrompt(client: OpencodeClient, sessionID: string, text: string): void {
    void client.session.prompt({ path: { id: sessionID }, body: { parts: [{ type: 'text', text }] } })
        .then((result) => {
            if (result.error) {
                logger.error('[SlashCommand]', 'Failed to send prompt:', result.error);
            }
        })
        .catch((err) => logger.error('[SlashCommand]', 'Prompt error:', err));
}

function dispatchSlashCommand(
    cmd: { targetTool: string },
    parsed: { args: { force?: boolean } },
    state: PluginState,
    msgInput: { sessionID: string; messages?: unknown[]; agent?: string },
    projectID: string,
    directory: string,
): void {
    if (cmd.targetTool === 'skill-review-trigger') {
        void spawnSkillReviewAgent({
            sessionID: msgInput.sessionID, projectID, directory,
            skillsRoot: state.skillStorage.getSkillsRoot(), memoryRoot: state.storage.getMemoryPath(),
            messages: (msgInput as Record<string, unknown>).messages as unknown[] || [],
            skillConfig: state.skillConfig, client: state.client!, reviewMode: 'skill-only',
        });
    } else if (cmd.targetTool === 'dream-approve') {
        sendSlashPrompt(state.client!, msgInput.sessionID, 'Please call the dream-approve tool to confirm deletion of expired memories. Do not explain, just call the tool.');
    } else if (cmd.targetTool === 'dream-reject') {
        sendSlashPrompt(state.client!, msgInput.sessionID, 'Please call the dream-reject tool to cancel pending expiry deletions. Do not explain, just call the tool.');
    } else {
        const forceArg = parsed.args.force ? ' with force=true' : '';
        sendSlashPrompt(state.client!, msgInput.sessionID, `Please call the ${cmd.targetTool} tool${forceArg} to run memory consolidation. Do not explain, just call the tool.`);
    }
}

function triggerAutoDream(state: PluginState, sessionID: string, projectID: string, directory: string): void {
    if (!state.config.enabled) { return }
    if (!state.autoDreamConfig.enabled) { return }
    const skip = automaticSkipReason(state.storage.getMemoryPath());
    if (skip) {
        logger.info('[AutoDream]', 'Automatic consolidation skipped:', skip, sessionID);
        return;
    }
    if (isConsolidationInProgress(state.storage.getMemoryPath())) { return }
    try {
        void handleChatMessageTrigger({
            sessionID, projectID, memoryRoot: state.storage.getMemoryPath(),
            directory, storage: state.storage, expiryConfig: state.expiryConfig,
            skillEnabled: state.skillConfig.enabled,
            forkConfig: forkMemorySnapshot(state),
        });
    } catch (error) {
        logger.error('[AutoDream]', 'chat.message hook error:', error);
    }
}

function tryDispatchSlashCommand(
    input: { sessionID: string; agent?: string; messages?: unknown[] },
    state: PluginState,
    projectID: string,
    directory: string,
): void {
    if (!state.slashCommandsEnabled || !state.client || input.agent) { return }
    try {
        const parts = (input as unknown as { parts?: Array<{ type: string; text?: string }> }).parts || [];
        const textPart = parts.find((p) => p.type === 'text');
        const messageContent = textPart?.text || '';
        if (!isSlashCommand(messageContent)) { return }
        const parsed = parseSlashCommand(messageContent, state.commandRegistry);
        if (!parsed.recognized) { return }
        const cmd = state.commandRegistry.lookup(parsed.command);
        if (cmd) {
            dispatchSlashCommand(
                cmd, parsed, state,
                input as unknown as { sessionID: string; messages?: unknown[]; agent?: string },
                projectID, directory,
            );
        }
    } catch (e) {
        logger.error('[ChatMessage]', 'Slash command handling error:', e instanceof Error ? e.message : String(e));
    }
}

async function handleChatMessageHook(
    input: { sessionID: string; agent?: string; messages?: unknown[] },
    state: PluginState,
    client: OpencodeClient,
    projectID: string,
    directory: string,
): Promise<void> {
    await refreshConfig(state);
    const sid = input.sessionID || '';
    let isBg = isForkedSession(sid);
    if (!isBg && !isSubagentSession(sid)) { await detectAndRegisterSubagent(sid, client) }
    isBg = isBg || isSubagentSession(sid);
    if (isBg) {
        if (state.autoDreamConfig.enabled && state.subagentHooksConfig.autoDreamGate) { triggerAutoDream(state, sid, projectID, directory) }
        return;
    }
    triggerAutoDream(state, sid, projectID, directory);
    tryDispatchSlashCommand(input, state, projectID, directory);
}

export const MemoryPlugin: Plugin = async (input: PluginInput, options: PluginOptions = {}) => {
    const rawDirectory = input.directory || 'default';
    const projectID = normalizeProjectPath(rawDirectory);
    const directory = input.directory || rawDirectory;
    const client = input.client;
    const fileConfig = await loadMemoryConfigFile(path.join(Global.Path.config, MEMORY_CONFIG_FILENAME))
    const mergedOptions = { ...fileConfig, ...options } as PluginConfig
    logger.info('[PluginInit]', 'rawDirectory:', rawDirectory, 'projectID:', projectID, 'normalized:', projectID !== rawDirectory);
    const slashCommandsEnabled = (mergedOptions.slashCommands as Record<string, unknown> | undefined)?.enabled ?? true;
    const state = await getState(projectID, directory, mergedOptions, client, options as PluginConfig);

    const hooks: Hooks = {
        dispose: async () => {
            stateMap.delete(projectID);
        },
        'event': async ({ event }) => handleSessionEvent(event as unknown as { type: string; properties?: Record<string, string> }, state, client, projectID, directory),
        'experimental.chat.system.transform': async (_input, output) => handleSystemTransform(_input.sessionID || '', state, client, output as unknown as { system: string[] }, projectID),
        'experimental.session.compacting': async (_input, output) => {
            await refreshConfig(state);
            const sid = _input.sessionID || '';
            if (!memoryConfigFor(state, sid).enabled) return;
            if (isForkedSession(sid)) return;
            const isSub = isSubagentSession(sid);
            if (isSub) {
                if (!state.subagentHooksConfig.memoryRecall) return;
            } else {
                await detectAndRegisterSubagent(sid, client);
                if (isSubagentSession(sid) && !state.subagentHooksConfig.memoryRecall) return;
            }
            try {
                const context = await injectionFor(state, sid).getCompactionContext();
                if (context) { output.context.push(context) }
            } catch (e) { logger.error('[Compacting]', 'Failed to get compaction context:', e instanceof Error ? e.message : String(e)); }
        },
        'experimental.chat.messages.transform': async (_input, output) => handleMessagesTransform(_input, output as unknown as MessagesTransformOutput, state, client),
        'tool.execute.before': async (input, output) => {
            await refreshConfig(state);
            const sid = input.sessionID || 'default';
            if (!memoryConfigFor(state, sid).enabled) return;
            if (input.tool !== 'question' || !expiryConfigFor(state, sid).enabled) return;
            // Only the flagged session's next question call is eligible, then clear the flag
            // unconditionally so dismiss / pre-notice /memory clear / non-matching questions
            // cannot leak the flag and re-attach stale details on later calls (see #3).
            if (!state.pendingExpiryNotice.has(sid)) return;
            state.pendingExpiryNotice.delete(sid);
            const questions = (output.args?.questions as ExpiryQuestion[] | undefined) ?? [];
            const target = questions.find(isExpiryQuestion);
            if (!target) return;
            try {
                const details = await readPendingExpiryDetails(state.storage);
                if (!details) return;
                target.details = details;
            } catch (e) {
                logger.error('[Expiry]', 'Failed to attach pending expiry details:', e instanceof Error ? e.message : String(e));
            }
        },
        'tool.execute.after': async (input, output) => handleToolExecuteAfter(input, state, client, projectID, directory),
        'experimental.text.complete': async (input, output) => {
            await refreshConfig(state);
            const sid = input.sessionID || 'default';
            if (!memoryConfigFor(state, sid).enabled) return;
            if (isForkedSession(sid)) return;
            const recallCfg = recallConfigFor(state, sid);
            const isSub = isSubagentSession(sid);
            const subHooks = state.subagentHooksConfig;
            if (isSub) {
                if (!subHooks.visibleRecall) state.pendingRecallMap.delete(sid);
                if (!subHooks.visibleWrite) state.pendingWriteMap.delete(sid);
                if (!subHooks.visibleRecall && !subHooks.visibleWrite)
                    return;
            } else {
                await detectAndRegisterSubagent(sid, client);
                if (isSubagentSession(sid)) {
                    const subHooks2 = state.subagentHooksConfig;
                    if (!subHooks2.visibleRecall) state.pendingRecallMap.delete(sid);
                    if (!subHooks2.visibleWrite) state.pendingWriteMap.delete(sid);
                    if (!subHooks2.visibleRecall && !subHooks2.visibleWrite)
                        return;
                }
            }
            const pendingWrite = state.pendingWriteMap.get(sid);
            const pendingRecall = state.pendingRecallMap.get(sid);
            const canShowWrite = pendingWrite && recallCfg.visibleWrite && (!isSubagentSession(sid) || subHooks.visibleWrite);
            const canShowRecall = pendingRecall && recallCfg.visibleRecall && (!isSubagentSession(sid) || subHooks.visibleRecall);
            logger.info('[TextComplete]', 'sid:', sid, 'pendingWrite:', pendingWrite || 'none', 'pendingRecall:', pendingRecall || 'none', 'canShowWrite:', canShowWrite, 'canShowRecall:', canShowRecall);
            let prefix = '';
            if (canShowWrite) {
                const writeMsg = `📝 Memory ${pendingWrite}`;
                if (!output.text.includes('📝 Memory')) {
                    prefix += writeMsg + `\n\n`;
                    logger.info('[TextComplete]', 'prepend writeMsg:', writeMsg.slice(0, 50));
                } else {
                    logger.debug('[TextComplete]', 'skip writeMsg (already in output.text)');
                }
                state.pendingWriteMap.delete(sid);
            }
            if (canShowRecall) {
                const recallMsg = `💡 ${pendingRecall}`;
                if (!output.text.includes('💡')) {
                    prefix += recallMsg + `\n\n`;
                    logger.info('[TextComplete]', 'prepend recallMsg:', recallMsg.slice(0, 50));
                } else {
                    logger.debug('[TextComplete]', 'skip recallMsg (already in output.text)');
                }
                state.pendingRecallMap.delete(sid);
            }
            if (prefix) {
                output.text = prefix + output.text;
            }
        },
'chat.message': async (input, output) => handleChatMessageHook(input as unknown as { sessionID: string; agent?: string; messages?: unknown[] }, state, client, projectID, directory),
        tool: {
            'memory-read': {
                description: 'Read project memories. (Auto-Memory feature)',
                args: {
                    name: z.string().optional().describe('Memory name to read'),
                },
                async execute(args: { name?: string }, ctx: ToolContext) {
                    if (!memoryConfigFor(state, ctx.sessionID).enabled) {
                        return 'Auto-Memory is disabled. Enable it via config: autoMemory.enabled = true';
                    }
                    try {
                        const name = args.name;
                        if (name) {
                            const memory = await state.storage.read(name);
                            if (!memory)
                                return 'Memory not found: ' + name;
                            let result = '## ' + memory.name + '\n\n' + memory.content;
                            if (memory.mtime) {
                                const ageDays = Math.round((Date.now() - memory.mtime) / (1000 * 60 * 60 * 24));
                                if (ageDays > 1) {
                                    result += `\n\n<system-reminder>This memory is ${ageDays} days old. Memories are point-in-time observations — claims about code behavior may be outdated. Verify against current code before asserting as fact.</system-reminder>`;
                                }
                            }
                            const notice = await getPendingExpiryNotice(state, ctx.sessionID);
                            if (notice) result += notice;
                            await showPendingExpiryToast(state);
                            return result;
                        }
                        const headers = await state.storage.list();
                        const stats = await state.storage.getStats();
                        let output = '## Project Memories (' + headers.length + ' total)\n\n';
                        for (let i = 0; i < headers.length; i++) {
                            const h = headers[i];
                            output += (i + 1) + '. **' + h.name + '** (' + h.type + ')\n';
                            output += '   ' + h.description + '\n\n';
                        }
                        output += '\n---\n\n**Stats:** ' + stats.total + ' total\n';
                        const notice = await getPendingExpiryNotice(state, ctx.sessionID);
                        if (notice) output += notice;
                        await showPendingExpiryToast(state);
                        return output;
                    }
                    catch (e) {
                        return e instanceof Error ? e.message : 'Unknown error';
                    }
                },
            },
            'memory-write': {
                description: 'Write or update a project memory. (Auto-Memory feature)',
                args: {
                    name: z.string().min(1).describe('Memory name'),
                    description: z.string().min(1).describe('One-line summary'),
                    type: z.enum(['user', 'feedback', 'project', 'reference']),
                    content: z.string().describe('Memory content'),
                    pin: z.boolean().optional().describe('Pin memory to prevent expiry (default: false)'),
                    ttl: z.number().optional().describe('Custom TTL in days (overrides type default)'),
                },
                async execute(args: { name: string; description: string; type: string; content: string; pin?: boolean; ttl?: number }, ctx: ToolContext) {
                    if (!memoryConfigFor(state, ctx.sessionID).enabled) {
                        return {
                            title: 'Auto-Memory disabled',
                            output: 'Auto-Memory is disabled. Enable it via config: autoMemory.enabled = true',
                            metadata: {},
                        };
                    }
                    try {
                        const existing = await state.storage.read(args.name);
                        const memory = await state.storage.write({
                            name: args.name,
                            description: args.description,
                            type: args.type as MemoryType,
                            content: args.content,
                            created: existing?.created,
                            pin: args.pin,
                            ttl: args.ttl,
                        });
                        const action = existing ? 'updated' : 'created';
                        const sid = ctx.sessionID || 'default';
                        state.memoryToolUsedThisTurn.add(sid);
                        const visibleWriteEnabled =
                            recallConfigFor(state, sid).visibleWrite &&
                            (!isSubagentSession(sid) || state.subagentHooksConfig.visibleWrite)
                        if (visibleWriteEnabled) {
                            const existing = state.pendingWriteMap.get(sid);
                            const writeText = `'${memory.name}' ${action}`;
                            state.pendingWriteMap.set(sid, existing ? existing + ', ' + writeText : writeText);
                        }
                        await showPendingExpiryToast(state);
                        const expiryNotice = await getPendingExpiryNotice(state, sid);
                        return {
                            title: visibleWriteEnabled ? `📝 Memory '${memory.name}' ${action}` : `Memory '${memory.name}' ${action}`,
                            output: `Memory ${memory.name} ${action}${expiryNotice ?? ''}`,
                            metadata: visibleWriteEnabled ? { notification: `📝 Memory '${memory.name}' ${action}` } : {},
                        };
                    }
                    catch (e) {
                        return {
                            title: 'Memory write error',
                            output: e instanceof Error ? e.message : 'Unknown error',
                            metadata: { error: true },
                        };
                    }
                },
            },
            'memory-search': {
                description: 'Search project memories. (Auto-Memory feature)',
                args: {
                    query: z.string().describe('Search query'),
                    limit: z.number().default(5),
                },
                async execute(args: { query: string; limit: number }, ctx: ToolContext) {
                    if (!memoryConfigFor(state, ctx.sessionID).enabled) {
                        return {
                            title: 'Auto-Memory disabled',
                            output: 'Auto-Memory is disabled. Enable it via config: autoMemory.enabled = true',
                            metadata: {}
                        };
                    }
                    try {
                        const query = args.query;
                        const limit = args.limit || 5;
                        const retrieval = retrievalFor(state, ctx?.sessionID);
                        const relevant = await retrieval.findRelevant(query, { limit, sessionID: ctx?.sessionID });
                        const memories = await retrieval.loadMemories(relevant);
                        let output = '## Search: ' + query + '\n\n';
                        for (let i = 0; i < memories.length; i++) {
                            const m = memories[i];
                            let content = m.content.slice(0, 200);
                            if (m.mtime) {
                                const ageDays = Math.round((Date.now() - m.mtime) / (1000 * 60 * 60 * 24));
                                if (ageDays > 1) {
                                    content += `\n<system-reminder>This memory is ${ageDays} days old. Verify against current code before asserting as fact.</system-reminder>`;
                                }
                            }
                            output += (i + 1) + '. **' + m.name + '**\n' + content + '\n\n';
                        }
                        const expiryNotice = await getPendingExpiryNotice(state, ctx?.sessionID);
                        if (expiryNotice) output += expiryNotice;
                        await showPendingExpiryToast(state);
                        const sid = ctx.sessionID || 'default';
                        const visibleRecallEnabled =
                            recallConfigFor(state, sid).visibleRecall &&
                            (!isSubagentSession(sid) || state.subagentHooksConfig.visibleRecall);
                        return {
                            title: visibleRecallEnabled ? '💡 Memory search: ' + query : 'Memory search: ' + query,
                            output: output,
                            metadata: { count: memories.length, query }
                        };
                    }
                    catch (e) {
                        return {
                            title: 'Memory search error',
                            output: e instanceof Error ? e.message : 'Unknown error',
                            metadata: { error: true }
                        };
                    }
                },
            },
            'memory-delete': {
                description: 'Delete a project memory. (Auto-Memory feature)',
                args: {
                    name: z.string().describe('Memory name to delete'),
                },
                async execute(args: { name: string }, ctx: ToolContext) {
                    if (!memoryConfigFor(state, ctx.sessionID).enabled) {
                        return {
                            title: 'Auto-Memory disabled',
                            output: 'Auto-Memory is disabled. Enable it via config: autoMemory.enabled = true',
                            metadata: {}
                        };
                    }
                    try {
                        const name = args.name;
                        const deleted = await state.storage.delete(name);
                        if (deleted) {
                            state.memoryToolUsedThisTurn.add(ctx.sessionID || 'default');
                        }
                        return {
                            title: deleted ? `Memory deleted: ${name}` : `Memory not found: ${name}`,
                            output: deleted ? 'Deleted: ' + name : 'Not found: ' + name,
                            metadata: { deleted, name }
                        };
                    }
                    catch (e) {
                        return {
                            title: 'Memory delete error',
                            output: e instanceof Error ? e.message : 'Unknown error',
                            metadata: { error: true }
                        };
                    }
                },
            },
            'dream-trigger': {
                description: 'Manually trigger memory consolidation (Auto Dream feature). Merges, deduplicates, and cleans up memory files and skills. Call when the user asks to consolidate/clean/merge memories ("整理记忆", "清理记忆", "合并记忆", "强制整理", "consolidate/clean up memories", "run dream") or types /dream or /dream-force; use force=true (bypasses thresholds) whenever the user explicitly requests it.',
                args: {
                    force: z.boolean().optional().default(false).describe('Force consolidation even if thresholds not met'),
                },
                async execute(args: { force?: boolean }, ctx: ToolContext) {
                    const sessionID = ctx?.sessionID || 'default';
                    if (!autoDreamConfigFor(state, sessionID).enabled) {
                        return 'Auto Dream is disabled. Enable it via config: autoDream.enabled = true';
                    }
                    try {
                        const force = args.force || false;
                        const memoryRoot = state.storage.getMemoryPath();
                        
                        const result = await executeAutoDream({
                            sessionID,
                            projectID: projectID,
                            memoryRoot,
                            directory: directory,
                            storage: state.storage,
                            skipGateCheck: force,
                            expiryConfig: expiryConfigFor(state, sessionID),
                            skillEnabled: skillsConfigFor(state, sessionID).enabled,
                            forkConfig: forkMemorySnapshot(state, sessionID),
                        });
                        
                        if (!result.success) {
                            return '## Dream Trigger Failed\n\n' + (result.error || 'Unknown error');
                        }
                        
                        return '## Dream Trigger Launched\n\n' +
                            '**Gate status:** time=' + (result.gateStatus?.timeGate ?? 'bypassed') + ', session=' + (result.gateStatus?.sessionGate ?? 'bypassed') + '\n\n' +
                            'Dream agent is running in the background. It will consolidate memories, release the lock, and update state autonomously.';
                    }
                    catch (e) {
                        return e instanceof Error ? e.message : 'Unknown error';
                    }
                },
            },
            'dream-approve': {
                description: 'Approve pending memory expiry deletions. Deletes all memories listed in .pending-expiry.json and clears the file.',
                args: {},
                async execute(_args: Record<string, unknown>, ctx: ToolContext) {
                    if (!expiryConfigFor(state, ctx?.sessionID).enabled) {
                        return 'Memory expiry is disabled.';
                    }
                    try {
                        const pending = await state.storage.readPendingExpiry();
                        if (!pending || pending.pendingDeletions.length === 0) {
                            return '## No Pending Expiry\n\nNo memories are pending deletion.';
                        }
                        let deletedCount = 0;
                        let failedCount = 0;
                        for (const d of pending.pendingDeletions) {
                            const ok = await state.storage.delete(d.name);
                            if (ok) deletedCount++;
                            else failedCount++;
                        }
                        await state.storage.clearPendingExpiry();
                        state.pendingExpiryToastShown = false;
                        let msg = `## Expiry Approved\n\nDeleted ${deletedCount} expired ${deletedCount === 1 ? 'memory' : 'memories'}.`;
                        if (failedCount > 0) msg += ` Failed to delete ${failedCount} ${failedCount === 1 ? 'memory' : 'memories'}.`;
                        return msg;
                    }
                    catch (e) {
                        return e instanceof Error ? e.message : 'Unknown error';
                    }
                },
            },
            'dream-reject': {
                description: 'Reject pending memory expiry deletions. Keeps all memories and clears .pending-expiry.json.',
                args: {},
                async execute(_args: Record<string, unknown>, ctx: ToolContext) {
                    if (!expiryConfigFor(state, ctx?.sessionID).enabled) {
                        return 'Memory expiry is disabled.';
                    }
                    try {
                        const pending = await state.storage.readPendingExpiry();
                        if (!pending || pending.pendingDeletions.length === 0) {
                            return '## No Pending Expiry\n\nNo memories are pending deletion.';
                        }
                        const count = pending.pendingDeletions.length;
                        await state.storage.clearPendingExpiry();
                        state.pendingExpiryToastShown = false;
                        return `## Expiry Rejected\n\nKept ${count} ${count === 1 ? 'memory' : 'memories'}. Pending expiry cleared.`;
                    }
                    catch (e) {
                        return e instanceof Error ? e.message : 'Unknown error';
                    }
                },
            },
            'skill-review-trigger': {
                description: 'Trigger the skill review agent to extract or update skills from this conversation. Call when the user asks to create/extract/review skills ("提取技能", "总结成技能", "save this as a skill", "review my skills") or types /auto-skill. Runs in the background as a forked session.',
                args: {},
                async execute(_args: Record<string, unknown>, ctx: ToolContext) {
                    if (!state.skillConfig.enabled) {
                        return 'Skills feature is disabled. Enable it via config: skills.enabled = true';
                    }
                    if (!state.client) {
                        return 'Skill review is unavailable (no client).';
                    }
                    try {
                        const result = await spawnSkillReviewAgent({
                            sessionID: ctx?.sessionID || 'default',
                            projectID,
                            directory,
                            skillsRoot: state.skillStorage.getSkillsRoot(),
                            memoryRoot: state.storage.getMemoryPath(),
                            messages: [],
                            skillConfig: state.skillConfig,
                            client: state.client,
                            reviewMode: 'skill-only',
                        });
                        return result.success
                            ? '## Skill Review Launched\n\nSkill review agent is running in the background. It will create/update skills and release the lock autonomously.'
                            : '## Skill Review Not Started\n\n' + (result.error || 'A review may already be in progress.');
                    }
                    catch (e) {
                        return e instanceof Error ? e.message : 'Unknown error';
                    }
                },
            },
            'skill-manage': skillManageTool,
            'skill-list': skillListTool,
            'skill-view': skillViewTool,
        },
    };
    for (const [name, tool] of Object.entries(hooks.tool ?? {})) {
        if (MEMORY_TOOLS.has(name)) hooks.tool![name] = gatedTool(tool, state);
    }
    return hooks;
};

export default MemoryPlugin;

