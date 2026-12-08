package org.deveco.code.session.ui.composer

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import org.deveco.code.MyMessageBundle
import java.awt.Component
import java.awt.KeyboardFocusManager
import java.util.concurrent.atomic.AtomicBoolean

private val log = Logger.getInstance("AttachmentFileChooser")

internal class AttachmentFileChooserGate {
    private val active = AtomicBoolean(true)
    private val inFlight = AtomicBoolean(false)

    val isActive: Boolean get() = active.get()

    fun tryBegin(): Boolean {
        if (!active.get()) return false
        if (!inFlight.compareAndSet(false, true)) return false
        if (active.get()) return true
        inFlight.set(false)
        return false
    }

    fun finish() {
        inFlight.set(false)
    }

    fun dispose() {
        active.set(false)
        finish()
    }
}

internal fun requestAttachmentFileChooser(
    project: Project,
    imagesOnly: Boolean,
    focusOwner: Component?,
    gate: AttachmentFileChooserGate,
    isOwnerActive: () -> Boolean,
    onFilesSelected: (Array<VirtualFile>) -> Unit,
) {
    if (!isOwnerActive() || !gate.tryBegin()) return
    ApplicationManager.getApplication().executeOnPooledThread {
        if (!isOwnerActive()) {
            gate.finish()
            return@executeOnPooledThread
        }

        // Passing null makes the platform restore last_opened_file_path, which may have
        // fallen out of the VFS cache and force PersistentFS work on the EDT.
        val initialDirectory = runCatching { resolveAttachmentChooserInitialDirectory(project) }.getOrNull()
        if (initialDirectory == null) {
            gate.finish()
            if (isOwnerActive()) log.warn("Cannot resolve an initial directory for the attachment file chooser")
            return@executeOnPooledThread
        }

        ApplicationManager.getApplication().invokeLater {
            if (!isOwnerActive()) {
                gate.finish()
                return@invokeLater
            }
            val actionFinished = AtomicBoolean(false)
            val action = createAttachmentFileChooserAction(
                project = project,
                imagesOnly = imagesOnly,
                initialDirectory = initialDirectory,
                onFilesSelected = onFilesSelected,
                isOwnerActive = isOwnerActive,
                onFinished = {
                    actionFinished.set(true)
                    gate.finish()
                },
            )
            val currentFocusOwner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
            val actionPlace = focusOwner?.takeIf { it.isShowing } ?: currentFocusOwner
            runCatching {
                ActionManager.getInstance().tryToExecute(
                    action,
                    null,
                    actionPlace,
                    ActionPlaces.UNKNOWN,
                    true,
                )
            }.onFailure { gate.finish() }.getOrThrow()
            if (!actionFinished.get()) gate.finish()
        }
    }
}

internal fun resolveAttachmentChooserInitialDirectory(
    project: Project,
    resolve: (String) -> VirtualFile? = LocalFileSystem.getInstance()::refreshAndFindFileByPath,
): VirtualFile? {
    if (project.isDisposed) return null
    return resolveFirstAttachmentDirectory(
        sequenceOf(project.basePath, System.getProperty("user.home")),
        resolve,
    )
}

internal fun resolveFirstAttachmentDirectory(
    candidates: Sequence<String?>,
    resolve: (String) -> VirtualFile?,
): VirtualFile? = candidates
    .filterNotNull()
    .map { it.replace('\\', '/') }
    .distinct()
    .firstNotNullOfOrNull(resolve)

internal fun createAttachmentFileChooserAction(
    project: Project,
    imagesOnly: Boolean,
    initialDirectory: VirtualFile,
    onFilesSelected: (Array<VirtualFile>) -> Unit,
    isOwnerActive: () -> Boolean = { true },
    onFinished: () -> Unit = {},
    isProjectActive: () -> Boolean = { !project.isDisposed },
    chooseFiles: (FileChooserDescriptor, Project, VirtualFile) -> Array<VirtualFile> =
        { descriptor, targetProject, toSelect ->
            FileChooser.chooseFiles(descriptor, targetProject, toSelect)
        },
): DumbAwareAction = object : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun actionPerformed(event: AnActionEvent) {
        try {
            if (!isProjectActive() || !isOwnerActive()) return
            val files = chooseFiles(createDescriptor(imagesOnly), project, initialDirectory)
            if (isProjectActive() && isOwnerActive()) onFilesSelected(files)
        } finally {
            onFinished()
        }
    }
}

private fun createDescriptor(imagesOnly: Boolean): FileChooserDescriptor =
    FileChooserDescriptor(true, false, false, false, false, true).apply {
        title = MyMessageBundle.message(
            if (imagesOnly) "composer.imageChooser.title" else "composer.fileChooser.title",
        )
        if (imagesOnly) {
            withExtensionFilter(
                MyMessageBundle.message("composer.imageChooser.filter"),
                *SUPPORTED_IMAGE_EXTENSIONS.toTypedArray(),
            )
        } else {
            withExtensionFilter(
                MyMessageBundle.message("composer.fileChooser.filter"),
                *SUPPORTED_FILE_CHOOSER_EXTENSIONS.toTypedArray(),
            )
        }
    }
