package org.deveco.code.session.model.command

private val TEMPLATE_PLACEHOLDER_REGEX = Regex("""\$(\d+)""")

// Mirrors the server's argument tokenizer (packages/core/src/session/template.ts):
// an "[Image N]" marker, a quoted string, or a bare non-space run — quotes trimmed.
private val TEMPLATE_ARGS_REGEX =
    Regex("""(?:\[Image\s+\d+\]|"[^"]*"|'[^']*'|[^\s"']+)""", RegexOption.IGNORE_CASE)
private val TEMPLATE_QUOTE_TRIM_REGEX = Regex("""^["']|["']$""")

// The server runs "!`cmd`" inline and substitutes the output before persisting
// (packages/opencode/src/session/prompt.ts). A client cannot reproduce that, so
// templates carrying it are detected and expansion is skipped.
private val TEMPLATE_SHELL_REGEX = Regex("!`[^`]+`")

/** True when [body] contains a server-executed "!`cmd`" inline shell substitution. */
internal fun hasShellSubstitution(body: String): Boolean = TEMPLATE_SHELL_REGEX.containsMatchIn(body)

/**
 * Deletes every "!`cmd`" block from [body], modeling a command that produced no
 * output — the local rendering the TUI's reverse matcher verifies against
 * (packages/tui/src/util/skill-match.ts).
 */
internal fun stripShellSubstitutions(body: String): String = body.replace(TEMPLATE_SHELL_REGEX, "")

/**
 * Expands a command [body] with [rawArgs], mirroring the server's
 * `SessionTemplate.expand` (packages/core/src/session/template.ts) so the client
 * can render the same text the backend persists as the turn's user message.
 */
internal fun expandCommandTemplate(body: String, rawArgs: String): String {
    val args = TEMPLATE_ARGS_REGEX.findAll(rawArgs)
        .map { it.value.replace(TEMPLATE_QUOTE_TRIM_REGEX, "") }
        .toList()
    val placeholders = TEMPLATE_PLACEHOLDER_REGEX.findAll(body)
        .map { it.groupValues[1].toIntOrNull() ?: 0 }
        .toList()
    val last = placeholders.maxOrNull() ?: 0
    val withArgs = TEMPLATE_PLACEHOLDER_REGEX.replace(body) { match ->
        val position = match.groupValues[1].toIntOrNull() ?: return@replace match.value
        val argIndex = position - 1
        when {
            argIndex < 0 || argIndex >= args.size -> ""
            position == last -> args.subList(argIndex, args.size).joinToString(" ")
            else -> args[argIndex]
        }
    }
    val template = withArgs.replace("\$ARGUMENTS", rawArgs)
    val appends = placeholders.isEmpty() && !body.contains("\$ARGUMENTS") && rawArgs.trim().isNotEmpty()
    return if (appends) template + "\n\n" + rawArgs else template
}
