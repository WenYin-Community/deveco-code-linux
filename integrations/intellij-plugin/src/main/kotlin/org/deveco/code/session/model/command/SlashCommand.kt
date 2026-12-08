package org.deveco.code.session.model.command

/**
 * The slash-command name the server would detect in [text]: the first
 * whitespace-delimited token after a leading `/`, or null when [text] is not a
 * slash invocation. [text] must be the string the server sees as its first
 * text part.
 */
internal fun slashCommandName(text: String): String? {
    val trimmed = text.trimStart()
    if (!trimmed.startsWith("/")) return null
    return trimmed.substring(1).takeWhile { !it.isWhitespace() }.ifEmpty { null }
}

/**
 * The argument string of the slash invocation in [text] (trimmed, empty when
 * the command is bare), mirroring the server's name/argument split.
 */
internal fun slashCommandArgs(text: String): String {
    val trimmed = text.trimStart()
    if (!trimmed.startsWith("/")) return ""
    return trimmed.substring(1).trim().split(Regex("\\s+"), limit = 2).getOrElse(1) { "" }.trim()
}
