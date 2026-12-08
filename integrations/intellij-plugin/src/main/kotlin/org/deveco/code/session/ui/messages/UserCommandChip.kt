package org.deveco.code.session.ui.messages

import org.deveco.code.session.model.command.CommandChoice
import org.deveco.code.session.model.command.CommandKind
import org.deveco.code.session.model.command.slashCommandName
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.ui.composer.AGENT_COMMANDS

/**
 * A slash command at the head of a user prompt, split into the chip metadata
 * and the remaining task text. The transcript resolves it from the prompt text
 * itself so replayed messages render the same way as freshly sent ones.
 */
internal data class UserCommandChip(
    val name: String,
    val icon: String,
    val body: String,
)

internal fun userCommandChip(text: String, commands: List<CommandChoice>): UserCommandChip? {
    val name = slashCommandName(text) ?: return null
    val command = commands.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: return null
    return UserCommandChip(
        name = command.name,
        icon = when {
            command.kind == CommandKind.SKILL -> "skill"
            command.name.lowercase() in AGENT_COMMANDS -> "panel-subagent"
            else -> "panel-terminal"
        },
        body = commandBody(text),
    )
}

/**
 * Display-only: the server echoes subagent and command turns as their expanded
 * text, while the item keeps the authored prompt. Try both so the chip still
 * renders even when [ConversationItem.User.displayText] lost the "/name" head.
 */
internal fun userCommandChip(item: ConversationItem.User, commands: List<CommandChoice>): UserCommandChip? =
    userCommandChip(item.displayText, commands)
        ?: item.text.takeIf { it != item.displayText }?.let { userCommandChip(it, commands) }

private fun commandBody(text: String): String {
    val trimmed = text.trimStart()
    val nameLength = trimmed.substring(1).takeWhile { !it.isWhitespace() }.length
    return trimmed.substring(1 + nameLength).trimStart()
}
