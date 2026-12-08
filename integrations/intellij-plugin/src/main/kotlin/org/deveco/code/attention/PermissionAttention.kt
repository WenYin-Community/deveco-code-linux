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
