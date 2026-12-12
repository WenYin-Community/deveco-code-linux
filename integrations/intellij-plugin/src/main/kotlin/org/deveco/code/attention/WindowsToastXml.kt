package org.deveco.code.attention

/** Windows toast allows five action buttons. */
private const val MAX_ACTIONS = 5

/**
 * Splits one notification body into the primary line and an optional secondary
 * block.
 *
 * Permission toasts carry the localized rule title first and the concrete
 * command/path on the following lines. Windows ignores text styling on
 * top-level toast text (hint-style only applies inside group/subgroup, which
 * reflows the whole toast), so the split only keeps the two parts as separate
 * text elements: a visual block break, not a smaller font.
 */
internal fun splitToastBody(text: String): Pair<String, String?> {
    val lines = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
    val primary = lines.firstOrNull() ?: text.trim()
    if (lines.size <= 1) return primary to null
    return primary to lines.drop(1).joinToString("\n")
}

/**
 * Builds the toast XML consumed by `notify_shim.dll`.
 *
 * Kept pure so escaping, the action budget and the empty-actions case are
 * testable without Windows. The shim owns the object-level tag/group; the XML
 * only carries content, actions and the optional `launch` string.
 *
 * Completion and error toasts are informational: they carry no input box and no
 * send button, so the only way to act on them is clicking through to the
 * session. Only permission toasts render action buttons.
 */
internal fun buildWindowsToastXml(
    title: String?,
    body: String,
    event: String,
    launchUri: String? = null,
    choices: List<AttentionChoice> = emptyList(),
    secondary: String? = null,
): String {
    val actions = toastActions(launchUri.orEmpty(), choices)
    return buildString {
        append("<toast duration=\"short\"")
        launchUri?.takeIf { it.isNotBlank() }?.let { append(" launch=\"").append(escapeXmlText(it)).append('"') }
        append("><visual><binding template=\"ToastGeneric\">")
        title?.takeIf { it.isNotBlank() }?.let { append("<text>").append(escapeXmlText(it)).append("</text>") }
        append("<text>").append(escapeXmlText(body)).append("</text>")
        // Secondary block: the concrete command/path (and, for an "always
        // allow", the scope it covers) under the rule title. Windows ignores
        // hint-style/hint-align on top-level text children, so styling here
        // would be dead weight: emit a plain text element for the block break.
        secondary?.takeIf { it.isNotBlank() }?.let {
            append("<text>").append(escapeXmlText(it)).append("</text>")
        }
        append("</binding></visual>")
        // Schema order is visual, audio?, commands?, actions?, header?
        // (element-toast); Windows is lenient, but emit the documented order.
        append("<audio src=\"ms-winsoundevent:Notification.Default\"/>")
        if (actions.isNotEmpty()) {
            append("<actions>")
            actions.forEach(::append)
            append("</actions>")
        }
        append("</toast>")
    }
}

private fun toastActions(launchUri: String, choices: List<AttentionChoice>): List<String> {
    val out = mutableListOf<String>()
    for (choice in truncateChoices(choices, MAX_ACTIONS)) {
        val arguments = when (val action = choice.action) {
            AttentionAction.Open -> launchUri
            is AttentionAction.Answer -> "$launchUri&answer=${percentEncode(action.optionId)}"
        }
        out +=
            "<action content=\"${escapeXmlText(choice.label)}\" activationType=\"foreground\" " +
            "arguments=\"${escapeXmlText(arguments)}\"/>"
    }
    return out
}

/**
 * Deduplicates by option id and, when the budget is exceeded, keeps rejection
 * options first so the user can always decline from the notification.
 */
private fun truncateChoices(choices: List<AttentionChoice>, slots: Int): List<AttentionChoice> {
    if (slots <= 0) return emptyList()
    val unique = choices.filter { it.id.isNotBlank() && it.label.isNotBlank() }.distinctBy { it.id }
    if (unique.size <= slots) return unique
    val rejects = unique.filter { it.isReject }
    val others = unique.filterNot { it.isReject }
    return (rejects.take(slots) + others).take(slots)
}

private fun percentEncode(value: String): String = buildString {
    for (byte in value.toByteArray(Charsets.UTF_8)) {
        val code = byte.toInt() and 0xFF
        val char = code.toChar()
        if ((char.isLetterOrDigit() && code < 0x80) || char in "-._~") {
            append(char)
        } else {
            append('%')
            append(HEX[code shr 4])
            append(HEX[code and 0x0F])
        }
    }
}

private const val HEX = "0123456789ABCDEF"
