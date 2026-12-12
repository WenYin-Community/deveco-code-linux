package org.deveco.code.attention

import com.agentclientprotocol.model.PermissionOption
import com.agentclientprotocol.model.PermissionOptionKind

/**
 * Maps ACP permission options to toast buttons.
 *
 * The toast shows the same options the in-IDE card shows; [label] supplies the
 * localized text so both surfaces read the same. Blank ids/labels are dropped
 * because the shim cannot represent them.
 */
internal fun permissionAttentionChoices(
    options: List<PermissionOption>,
    label: (String) -> String,
): List<AttentionChoice> = options.mapNotNull { option ->
    val id = option.optionId.value
    val text = label(option.name)
    if (id.isBlank() || text.isBlank() || !AttentionActivation.ATTENTION_OPTION_ID.matches(id)) {
        // A button whose id cannot be parsed back would be shown but unable to
        // answer; the in-IDE card remains the way to choose it.
        null
    } else {
        AttentionChoice(
            id = id,
            label = text,
            isReject =
            option.kind == PermissionOptionKind.REJECT_ONCE || option.kind == PermissionOptionKind.REJECT_ALWAYS,
        )
    }
}

/**
 * Toast body for a permission prompt: the rule title, then the concrete target
 * on its own line. Windows ignores text styles outside group/subgroup, so the
 * split is a block break rather than a smaller font.
 */
internal fun permissionToastDetail(requestTitle: String, detail: String): String =
    if (detail.isBlank()) requestTitle else "$requestTitle\n$detail"

private val credentialMarkers = listOf(
    Regex(
        """(?i)pass(word|wd|phrase)|token|secret|(?:api|private|access)[-_]?key|authorization|bearer|cookie|credential""",
    ),
    Regex("""(?i)[?&](?:auth(?:[_-]?code)?|key|(?:[\w-]+[-_])?sig(?:nature)?|session(?:[_-]?id)?|sid|code)="""),
    Regex("""(?i)://[^\s/]*@|[\w-]{48,}|\b\w*(?:PASS|PWD|KEY|_AUTH)="""),
    Regex("""(?:^|\s)["']?--(?:auth|user|pass|pwd|key|header|proxy-user)\b"""),
    // Short flags are tool-specific and case-sensitive. curl accepts clusters such as -su.
    Regex("""(?i:\bcurl\b)[^\n]*\s["']?-[a-zA-Z0-9#]*[uUHb]"""),
    Regex(
        """(?i:\b(?:mysql|mysqldump|mariadb|mariadb-dump|sshpass|(?:docker|podman)(?:\.exe)?\s+login)\b)[^\n]*\s["']?-p""",
    ),
    Regex("""(?i:\bsqlcmd\b)[^\n]*\s["']?-P"""),
    Regex("""(?i:\b(?:redis|valkey|keydb)-cli\b)[^\n]*\s["']?-a"""),
    Regex("""(?i:\bopenssl\b)[^\n]*\s["']?-(?:k|pass(?:in|out)?)\b"""),
)

internal fun hasPermissionCredentials(text: String): Boolean = credentialMarkers.any { it.containsMatchIn(text) }
