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

private val log = Logger.getInstance("AttachmentFileChooser")

internal fun requestAttachmentFileChooser(
    project: Project,
    imagesOnly: Boolean,
    focusOwner: Component?,
    onFilesSelected: (Array<VirtualFile>) -> Unit,
) {
    if (project.isDisposed) return
    ApplicationManager.getApplication().executeOnPooledThread {
        if (project.isDisposed) return@executeOnPooledThread

        // Passing null makes the platform restore last_opened_file_path, which may have
        // fallen out of the VFS cache and force PersistentFS work on the EDT.
        val initialDirectory = resolveAttachmentChooserInitialDirectory(project)
        if (initialDirectory == null) {
            log.warn("Cannot resolve an initial directory for the attachment file chooser")
            return@executeOnPooledThread
        }

        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val action = createAttachmentFileChooserAction(
                project = project,
                imagesOnly = imagesOnly,
                initialDirectory = initialDirectory,
                onFilesSelected = onFilesSelected,
            )
            val currentFocusOwner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
            val actionPlace = focusOwner?.takeIf { it.isShowing } ?: currentFocusOwner
            ActionManager.getInstance().tryToExecute(
                action,
                null,
                actionPlace,
                ActionPlaces.UNKNOWN,
                true,
            )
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
    chooseFiles: (FileChooserDescriptor, Project, VirtualFile) -> Array<VirtualFile> =
        { descriptor, targetProject, toSelect ->
            FileChooser.chooseFiles(descriptor, targetProject, toSelect)
        },
): DumbAwareAction = object : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun actionPerformed(event: AnActionEvent) {
        if (project.isDisposed) return
        onFilesSelected(chooseFiles(createDescriptor(imagesOnly), project, initialDirectory))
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
