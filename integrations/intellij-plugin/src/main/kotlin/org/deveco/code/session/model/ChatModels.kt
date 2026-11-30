package org.deveco.code.session.model

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.SnapshotStateMap
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.DevEcoHttpApi

/** Two-level navigation of the subagent details panel. */
internal enum class SubagentDetailsView { LIST, DETAIL }

/**
 * One tab of the in-panel subagent tab strip: either the session's subagent
 * list or a single child session's transcript. Tabs are controller-owned so
 * they survive recomposition; several DETAIL tabs may coexist (same titles
 * allowed), each keyed by its child session.
 */
internal data class SubagentTab(
    val id: String,
    val view: SubagentDetailsView,
    val childSessionId: String,
    val title: String,
)

/**
 * Read-only fetch state of one child session's transcript, mirroring the
 * [org.deveco.code.session.SessionController.pendingElicitation] pattern:
 * controller-owned so the fetch survives recomposition and tab switches.
 */
internal data class SubagentDetailsState(
    val childSessionId: String,
    val title: String,
    val loading: Boolean,
    val entries: List<DevEcoHttpApi.TranscriptEntry> = emptyList(),
    val messageCount: Int = 0,
    val truncated: Boolean = false,
    val error: String? = null,
)

internal data class ModelChoice(
    override val id: String,
    override val name: String,
    val providerId: String = "",
    val modelId: String = "",
) : LabeledChoice

internal data class ModeChoice(override val id: String, override val name: String) : LabeledChoice

internal interface LabeledChoice {
    val id: String
    val name: String
}

internal data class CommandChoice(
    val name: String,
    val description: String,
    val kind: CommandKind = CommandKind.COMMAND,
    // Subtask commands persist a user message replay emits no chunk for; see
    // SessionController.savesReplayableSlashText.
    val subtask: Boolean = false,
)

internal enum class CommandKind { COMMAND, SKILL, MCP }

internal object CommandKindInference {
    private val DEVECO_DEFAULT_SKILLS = setOf(
        "customize-deveco",
        "deveco-cli",
    )

    fun infer(name: String, source: String? = null): CommandKind = when {
        source.equals("skill", true) -> CommandKind.SKILL
        source.equals("mcp", true) -> CommandKind.MCP
        source != null -> CommandKind.COMMAND
        name in DEVECO_DEFAULT_SKILLS -> CommandKind.SKILL
        else -> CommandKind.COMMAND
    }
}

internal data class AttachmentItem(
    val name: String,
    val path: String,
    val mimeType: String,
    val isImage: Boolean,
    val thumbnail: ByteArray? = null,
    val originalBytes: ByteArray? = null,
    // Send payload compressed at ADD time (方案一): the send path reads this cache
    // instead of re-running decode/scale/encode, shrinking the seconds-long
    // attachment-prep window — during which an immediate stop was swallowed — to
    // milliseconds. Derived cache, not identity: excluded from equals/hashCode and
    // stripped before persistence (prompt history / view state) and before message
    // rendering (conversation items keep render-only copies).
    val optimizedBytes: ByteArray? = null,
    // Mime of the cached payload, decided at add time against the add-time
    // original ("image/jpeg" when re-encoded, source mime when kept as-is).
    // Lets the send path pick the mime without re-reading the file.
    val optimizedMime: String? = null,
) {
    // Structural equality for List.contains() etc. — data class with ByteArray needs manual fix.
    // optimizedBytes is deliberately excluded: it is a derived send cache, not identity.
    override fun equals(other: Any?): Boolean = other is AttachmentItem &&
        other.name == name && other.path == path && other.mimeType == mimeType &&
        other.isImage == isImage &&
        other.thumbnail?.contentEquals(thumbnail ?: ByteArray(0)) != false &&
        other.originalBytes?.contentEquals(originalBytes ?: ByteArray(0)) != false
    override fun hashCode(): Int = name.hashCode() * 31 + path.hashCode() * 17 + mimeType.hashCode()
}

internal data class PermissionChoice(val name: String, val select: () -> Unit)

internal data class ElicitationOptionItem(val value: String, val label: String, val description: String? = null)

internal data class ElicitationFieldItem(
    val key: String,
    val title: String,
    val question: String,
    val options: List<ElicitationOptionItem>,
    val multiple: Boolean,
    val required: Boolean,
    val allowCustom: Boolean,
)

internal data class ElicitationItem(
    val title: String,
    val fields: List<ElicitationFieldItem>,
    val onSubmit: (Map<String, List<String>>?) -> Unit,
    // Draft answer state lives on the item (controller-owned) so a tab switch,
    // which disposes the dialog composition, keeps selections and custom text.
    val selections: SnapshotStateMap<String, Set<String>> = mutableStateMapOf(),
    val customAnswers: SnapshotStateMap<String, String> = mutableStateMapOf(),
)

internal enum class PermissionMode(val id: String, private val labelKey: String) {
    RECOMMENDED("recommended", "permission.mode.recommended"),
    SANDBOX("sandbox", "permission.mode.default"),
    AUTO("auto", "permission.mode.auto"),
    ;

    val label: String get() = MyMessageBundle.message(labelKey)
}
