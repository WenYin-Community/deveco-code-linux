package org.deveco.code.session

import org.deveco.code.session.ledger.MessageRestoreDisposition
import org.deveco.code.session.ledger.MessageRestorePlan
import org.deveco.code.session.ledger.ledgerPathKey
import org.deveco.code.session.ledger.resolveLedgerPath
import java.nio.file.Path

internal enum class EditPromptRestoreKind {
    NONE,
    RESTORE,
    BLOCKED,
}

internal data class EditPromptRestorePreview(
    val sourceServerId: String,
    val kind: EditPromptRestoreKind,
    val files: List<String>,
) {
    val requiresConfirmation: Boolean
        get() = kind != EditPromptRestoreKind.NONE
}

internal fun buildEditPromptRestorePreview(
    sourceServerId: String,
    plan: MessageRestorePlan?,
    unsavedPaths: Collection<String>,
    workingDirectory: Path?,
): EditPromptRestorePreview {
    if (plan == null) {
        return EditPromptRestorePreview(sourceServerId, EditPromptRestoreKind.BLOCKED, emptyList())
    }
    val changed = plan.items.filter { it.disposition != MessageRestoreDisposition.UNCHANGED }
    if (changed.isEmpty() && unsavedPaths.isEmpty()) {
        return EditPromptRestorePreview(sourceServerId, EditPromptRestoreKind.NONE, emptyList())
    }
    val blocked = unsavedPaths.isNotEmpty() || changed.any {
        it.disposition == MessageRestoreDisposition.KEEP_CURRENT ||
            it.disposition == MessageRestoreDisposition.UNSUPPORTED
    }
    val files = LinkedHashMap<String, String>()
    changed.forEach { item ->
        files.putIfAbsent(
            ledgerPathKey(item.pathRaw, workingDirectory),
            editPromptDisplayPath(item.pathRaw, workingDirectory),
        )
    }
    unsavedPaths.forEach { pathRaw ->
        files.putIfAbsent(
            ledgerPathKey(pathRaw, workingDirectory),
            editPromptDisplayPath(pathRaw, workingDirectory),
        )
    }
    return EditPromptRestorePreview(
        sourceServerId = sourceServerId,
        kind = if (blocked) EditPromptRestoreKind.BLOCKED else EditPromptRestoreKind.RESTORE,
        files = files.values.toList(),
    )
}

private fun editPromptDisplayPath(raw: String, workingDirectory: Path?): String {
    val resolved = resolveLedgerPath(raw, workingDirectory)
    val base = workingDirectory?.toAbsolutePath()?.normalize()
    val relative = if (resolved != null && base != null && resolved.startsWith(base)) {
        base.relativize(resolved).toString()
    } else {
        null
    }
    return (relative?.takeIf { it.isNotBlank() } ?: raw).replace('\\', '/')
}
