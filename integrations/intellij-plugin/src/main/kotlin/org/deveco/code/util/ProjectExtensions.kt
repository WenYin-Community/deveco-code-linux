package org.deveco.code.util

import com.intellij.ide.actions.ShowSettingsUtilImpl
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import java.nio.file.Path

val devecoStorageRoot: Path =
    Path.of(PathManager.getSystemPath(), "deveco-code", "v1").toAbsolutePath().normalize()

val opencodeConfigDir: Path = devecoStorageRoot.resolve("config")

fun Project.runInEdt(action: () -> Unit) {
    ApplicationManager.getApplication().invokeLater {
        if (!isDisposed) action()
    }
}

/**
 * Opens a DevEco Studio product settings page (e.g. "ai.coding.models") on the
 * next top-level EDT dispatch instead of inside the caller's dispatch.
 * showSettingsDialog builds the whole configurable tree on the EDT — seconds
 * of work that must not run inside a Compose pointer/key handler from the chat
 * panel (the nested modal's event pump would then interleave with the model
 * dropdown popup's disposal and focus handoff). Dropped if the project closes
 * before the dispatch runs.
 */
fun Project.openProductSettings(id: String, filter: String? = null) {
    runInEdt { ShowSettingsUtilImpl.showSettingsDialog(this, id, filter) }
}

/**
 * Resolves [path] to a VirtualFile, forcing a synchronous VFS refresh so files
 * just written by external processes (the agent CLI, shell commands) become
 * visible even when the file watcher has not caught up. Relative paths are
 * resolved against the project base path.
 *
 * Must not be called on the EDT — it blocks until the EDT write action completes.
 */
fun Project.resolveVirtualFileWithRefresh(path: String): VirtualFile? {
    // Search rows keep the grep "<path>:" header verbatim, so persisted toolPath values carry
    // exactly one separator colon; Windows Path.of rejects any colon outside the drive letter,
    // so strip that one colon and degrade any other malformed path to "not found" instead of
    // throwing. Stripping a single colon keeps a POSIX file whose name really ends in ":"
    // (header "<path::>") resolvable.
    val trimmed = path.trim().removeSuffix(":")
    if (trimmed.isEmpty()) return null
    val rawPath = runCatching { Path.of(trimmed) }.getOrNull() ?: return null
    val resolved = if (rawPath.isAbsolute) {
        rawPath
    } else {
        val base = basePath ?: return null
        Path.of(base).resolve(rawPath)
    }.normalize().toString().replace('\\', '/')
    // False positives such as npm package specs can look like files but do
    // not exist. Refreshing their parent subtree in the VFS can freeze the
    // EDT, so reject missing paths before touching the VFS.
    val file = java.io.File(resolved)
    if (!file.exists()) return null
    // A directory must never reach the sync refresh below: refreshing one
    // rescans its subtree inside the EDT write action, freezing the IDE for
    // the whole scan. The io stat is authoritative for the kind, and no caller
    // needs a directory's children (they only preview or open the entry
    // itself), so the cached VirtualFile is all a directory ever yields.
    if (file.isDirectory) {
        return LocalFileSystem.getInstance().findFileByPathIfCached(resolved)
    }
    if (!file.isFile) return null
    // The sync VFS refresh must run on the EDT inside a full write action: on a background
    // thread it deadlocks with the EDT, and a write-intent read action is not write-safe —
    // when the refresh has to fire VFS events for a file missing from the VFS,
    // TransactionGuard rejects it with "Write-unsafe context!".
    return WriteAction.computeAndWait<VirtualFile?, Exception>({
        LocalFileSystem.getInstance().refreshAndFindFileByPath(resolved)
    }, ModalityState.nonModal())
}

fun errorMessage(e: Throwable): String {
    var current = e
    val seen = java.util.Collections.newSetFromMap(
        java.util.IdentityHashMap<Throwable, Boolean>(),
    )
    while (seen.add(current)) {
        val cause = current.cause ?: break
        if (cause === current) break
        val wrapper = current is java.lang.reflect.InvocationTargetException ||
            current is java.util.concurrent.ExecutionException ||
            current is java.util.concurrent.CompletionException
        val message = current.message
        if (!wrapper && !message.isNullOrBlank() && message != cause.toString()) break
        current = cause
    }
    return current.message?.takeIf { it.isNotBlank() } ?: current.javaClass.simpleName
}
