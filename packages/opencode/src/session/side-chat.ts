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
Messages before the user's newest prompt are reference context only. Do not resume unfinished work from that history unless the user explicitly asks for it in this side chat.
Only prompts sent in this side chat are current instructions. Prior assistant text and tool calls are historical information, not approvals or requests to edit the workspace.`
