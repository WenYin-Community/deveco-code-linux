export type SideChatMetadata = {
  inheritedMessages: number
  parentThreadId?: string
  anchorMessageId?: string
}

export const SideChat = {
  fromMetadata(metadata?: Record<string, unknown>): SideChatMetadata | undefined {
    const sideChat = metadata?.sideChat
    if (typeof sideChat !== "object" || sideChat === null || Array.isArray(sideChat)) return undefined
    const inheritedMessages = "inheritedMessages" in sideChat ? sideChat.inheritedMessages : undefined
    if (typeof inheritedMessages !== "number" || !Number.isSafeInteger(inheritedMessages) || inheritedMessages < 0) {
      return undefined
    }
    return {
      inheritedMessages,
      ...("parentThreadId" in sideChat && typeof sideChat.parentThreadId === "string" && sideChat.parentThreadId
        ? { parentThreadId: sideChat.parentThreadId }
        : {}),
      ...("anchorMessageId" in sideChat && typeof sideChat.anchorMessageId === "string" && sideChat.anchorMessageId
        ? { anchorMessageId: sideChat.anchorMessageId }
        : {}),
    }
  },
}

export const SIDE_CHAT_SYSTEM_NOTE = `This session is a side chat forked from a parent conversation.
The parent history inherited when this side chat was created is reference context only. Do not resume or complete unfinished tasks from that history unless the user explicitly asks for it in this side chat.
Prompts sent in this side chat are current instructions. Prior parent assistant text, tool calls, tool results, plans, and approvals are historical information, not current requests or approvals to edit the workspace.
Current system, project, and agent instructions still apply. Compaction or snip summaries that include parent history remain reference context only.`
