package org.deveco.code.session.panel

import org.deveco.code.util.MAX_TEXT_FILE_BYTES
import org.deveco.code.util.TextFileSnapshot
import org.deveco.code.util.readTextFileSnapshot
import java.nio.file.Files
import java.nio.file.Path

/**
 * Resolves a tool path inside the session worktree. Absolute paths are legal
 * when they resolve inside the root; any `..`/link escape is rejected.
 */
internal fun resolveTurnChangePath(basePath: String?, pathText: String): Path? {
    val raw = runCatching { Path.of(pathText) }.getOrNull() ?: return null
    val base = basePath?.takeIf { it.isNotBlank() }
        ?.let { runCatching { Path.of(it).toAbsolutePath().normalize() }.getOrNull() }
        ?: return null
    val resolved = if (raw.isAbsolute) raw.normalize() else base.resolve(raw).normalize()
    if (!resolved.startsWith(base)) return null
    if (hasUnsafeLink(base, resolved)) return null
    return resolved
}

private fun hasUnsafeLink(base: Path, resolved: Path): Boolean {
    var current: Path? = resolved
    while (current != null && current != base && current.startsWith(base)) {
        if (Files.isSymbolicLink(current)) return true
        current = current.parent
    }
    return false
}

/**
 * Strict UTF-8 read used by every write-back path. Missing is `(false, null)`;
 * an empty file is `(true, "")`. Binary, oversized or unreadable files are
 * null and therefore cannot be written back.
 */
internal fun readTurnChangeFile(path: Path): ChangeFileSide? = when (val snapshot = readTextFileSnapshot(path)) {
    TextFileSnapshot.Missing -> ChangeFileSide(false, null)

    // Keep the decoded BOM character: writing the snapshot back must restore
    // the file byte-for-byte. Comparison paths strip it explicitly.
    is TextFileSnapshot.Text -> ChangeFileSide(true, snapshot.value)

    TextFileSnapshot.BinaryOrOversized, TextFileSnapshot.Unreadable -> null
}
