/**
 * Leaf module shared by the Snip engine (`snip.ts`) and the model projection
 * (`message-v2.ts`). Deliberately has NO imports from the session package so
 * that `message-v2 ← snip-shared → snip → compaction → message-v2` does not
 * form a circular import. Pure constants and a pure function only.
 */

/**
 * Generic placeholder substituted for snipped (History Snip Compact)
 * Read/Grep/Glob tool results when projecting to the model. Preserves
 * tool_use/tool_result pairing; the original output stays in storage for UI
 * replay.
 */
 export const SNIP_PLACEHOLDER = '该轮主要是前期探索搜索，最终信息已在后续文本中保留';

 /**
  * System-prompt note explaining the `[turn_XXXXXX]` marker appended to user
  * messages. Injected alongside `injectMessageIds` so the model understands the
  * tag is a conversation-turn reference, NOT a device/emulator/session ID.
  */
 export const TURN_TAG_SYSTEM_NOTE = [
   "Conversation turns are tagged: each user message ends with a marker of the form [turn_xxxxxx] (for example [turn_a1b2c3]).",
   "This is a conversation-turn reference injected by the system's history-compression feature so individual turns can be identified.",
   "It is NOT a device ID, emulator ID, serial number, or any other kind of system identifier.",
   "Do not interpret it as a device or emulator identifier, do not pass it to device-related tools (such as start_app), and do not echo it back in your responses.",
 ].join('\n');

const TURN_TAG_RE = /\[turn_[0-9a-z]{6}\]/g;
const TURN_TAG_PREFIX = '[turn_';
const TURN_TAG_SUFFIX_LEN = 7; // 6 base36 chars + ']'

/**
 * Remove any `[turn_xxxxxx]` markers a model may have echoed back into its
 * own response. Markers are only ever meant for user messages in the model
 * projection; they must never surface in assistant output.
 */
export function stripTurnTags(text: string): string {
  return text.replace(TURN_TAG_RE, '');
}

export interface TurnTagFilter {
  /** Feed a streaming chunk; returns safe-to-emit text with markers removed. */
  push(chunk: string): string;
  /** Flush any held suffix (e.g. a literal partial prefix that never completed). */
  flush(): string;
}

/**
 * Streaming-safe `stripTurnTags`. Holds back a trailing suffix that could be
 * the start of a `[turn_xxxxxx]` marker split across chunks, so streaming
 * deltas never briefly display a marker prefix to the user.
 */
export function createTurnTagFilter(): TurnTagFilter {
  let pending = '';
  return {
    push(chunk) {
      pending = stripTurnTags(pending + chunk);
      const start = partialTurnTagStart(pending);
      if (start < 0) {
        const out = pending;
        pending = '';
        return out;
      }
      const out = pending.slice(0, start);
      pending = pending.slice(start);
      return out;
    },
    flush() {
      const out = pending;
      pending = '';
      return out;
    },
  };
}

function partialTurnTagStart(text: string): number {
  const maxLen = Math.min(text.length, TURN_TAG_PREFIX.length + TURN_TAG_SUFFIX_LEN - 1);
  for (let len = maxLen; len > 0; len--) {
    const start = text.length - len;
    if (text[start] !== '[') continue;
    const suffix = text.slice(start);
    if (TURN_TAG_PREFIX.startsWith(suffix)) return start;
    if (!suffix.startsWith(TURN_TAG_PREFIX)) continue;
    const rest = suffix.slice(TURN_TAG_PREFIX.length);
    if (/^[0-9a-z]{0,6}$/.test(rest)) return start;
  }
  return -1;
}

/**
 * Derive a short, deterministic 6-char base36 turn id from a message id.
 * Used to tag user queries ([turn_XXXXXX]) in the model projection and to record
 * snipped turn ids in the boundary marker. Pure — same input always yields the
 * same output, so the tag in a user message matches the id recorded in a snip
 * boundary.
 */
export function deriveShortId(messageID: string): string {
  // FNV-1a inspired deterministic hash over the full message id string.
  let hash = 0x811c9dc5
  for (let i = 0; i < messageID.length; i++) {
    hash ^= messageID.charCodeAt(i)
    hash = Math.imul(hash, 0x01000193)
  }
  // Force unsigned and render in base36, take 6 chars.
  return (hash >>> 0).toString(36).padStart(6, '0').slice(0, 6);
}
