package org.deveco.code.session.ui.composer

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import org.deveco.code.session.SessionController
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetAdapter
import java.awt.dnd.DropTargetDragEvent
import java.awt.dnd.DropTargetDropEvent
import java.awt.dnd.DropTargetEvent
import java.awt.dnd.DropTargetListener
import java.awt.event.ContainerEvent
import java.awt.event.ContainerListener
import java.awt.event.HierarchyListener
import java.io.File

private val log = Logger.getInstance("ComposerDropTarget")

// Installs an AWT DropTarget for OS file-manager drags on the chat editor
// panel. Compose's own receiveContent API throws NotImplementedError on the
// platform Compose line ("Modifier.receiveContent isn't supported in Compose
// Multiplatform yet") and composition exposes no view accessor, so the target
// lives on the host AWT panel. Dropped files funnel through the same
// addAttachmentFiles path as the file chooser, so dedupe, image thumbnails
// and add-time compression behave identically.
//
// The drag surface is deeper than the wrapper: the platform Compose fork binds
// its own DropTarget into the skiko subtree (the asynchronously-built
// ComposePanel / surface layer), and AWT delivers drags to the DEEPEST
// component with a DropTarget — so a wrapper-only target never fires. The
// subtree is covered recursively and a ContainerListener stays armed on every
// covered container, so components that join AFTER the install (the skiko
// surface is built asynchronously) are covered on arrival — HierarchyEvents
// only reach the component whose own ancestry changed, never the parent, so
// a root-level listener alone cannot see later additions. The hierarchy
// listener still re-covers the tree when the panel becomes showing, which
// reclaims components where the platform installed its own target after ours.
// Coverage claims remember the target they replaced and restore it on detach,
// so a host shared with other tabs never breaks their own drag handling.
internal fun installComposerFileDrop(
    panel: Component,
    controllerProvider: () -> SessionController?,
    enabledProvider: () -> Boolean,
    onDragStateChanged: (Boolean) -> Unit,
    // componentAdded and the showing re-cover consult this gate. A host shared
    // with tabs that embed their own DnD targets (the panel's browser and
    // terminal SwingPanel embeds) keeps it closed unless its composer is the
    // one actually showing, so those embeds keep their own drag handling.
    canClaimSubtree: () -> Boolean = { true },
): ComposerDropHandle {
    val listener = object : DropTargetAdapter() {
        override fun dragEnter(e: DropTargetDragEvent) {
            updateDragState(e)
        }

        override fun dragOver(e: DropTargetDragEvent) {
            updateDragState(e)
        }

        override fun dragExit(e: DropTargetEvent) {
            onDragStateChanged(false)
        }

        override fun drop(e: DropTargetDropEvent) {
            onDragStateChanged(false)
            // The controller is captured at drop time: the resolve below runs
            // asynchronously, and re-reading the provider after the user
            // switched sessions would hand the files to the newly bound one.
            // The commit re-checks the identity instead of trusting a stale
            // null.
            val controller = controllerProvider()
            if (controller == null || !enabledProvider()) {
                e.rejectDrop()
                return
            }
            e.acceptDrop(DnDConstants.ACTION_COPY)
            val files = transferableFiles(e.transferable)
            if (files.isNullOrEmpty()) {
                e.dropComplete(false)
                return
            }
            // VFS resolution off the EDT: refreshAndFindFileByIoFile is
            // synchronous and a batch of dropped files would block the
            // UI thread. The drop is already accepted; the attachment
            // chips appear after the background resolve completes. The
            // attachment state mutation is then applied back on the EDT,
            // matching every other attachment path.
            ApplicationManager.getApplication().executeOnPooledThread {
                val vfiles = files.mapNotNull(::dropFileToVirtualFile)
                if (vfiles.isNotEmpty()) {
                    ApplicationManager.getApplication().invokeLater {
                        if (controllerProvider() === controller) {
                            addAttachmentFiles(controller, vfiles) { controllerProvider() === controller }
                        }
                    }
                }
            }
            e.dropComplete(true)
        }

        private fun updateDragState(e: DropTargetDragEvent) {
            val supported = enabledProvider() && e.isDataFlavorSupported(DataFlavor.javaFileListFlavor)
            onDragStateChanged(supported)
            e.acceptDrag(if (supported) DnDConstants.ACTION_COPY else DnDConstants.ACTION_NONE)
        }
    }

    val coverage = ComposerDropCoverage(listener, canClaimSubtree)
    coverage.attach(panel)
    val hierarchyListener = HierarchyListener {
        if (panel.isShowing && canClaimSubtree()) coverage.attach(panel)
    }
    panel.addHierarchyListener(hierarchyListener)
    return ComposerDropHandle(coverage, hierarchyListener)
}

// Covers a component subtree with the drop target and keeps itself armed on
// every covered container: components joining AFTER the install (the skiko
// surface is built asynchronously) are covered on arrival, and a subtree that
// leaves the host gets every claim of ours restored — a component that
// carried a foreign DropTarget when it was claimed (the terminal's
// drag-to-paste, CEF's own) gets that target back, so embeds in a shared host
// never lose their own drag handling.
//
// attach() is idempotent: AWT does not dedup same-instance listener
// registrations (verified against JDK 21: N adds stack N dispatching
// entries), and re-cover walks — panel showing transitions, every side-chat
// activation — arrive repeatedly over the editor's lifetime. Stacked
// registrations would multiply every later ContainerEvent's dispatch and one
// removeContainerListener could only ever cancel one add, leaving residue on
// a disposed editor. So the registration and the DropTarget creation happen
// exactly once per claim; only a component whose target was replaced in the
// meantime (the platform binds its own into the skiko subtree) is re-claimed,
// without re-registering the listener.
internal class ComposerDropCoverage(
    private val dropListener: DropTargetListener,
    private val canClaimSubtree: () -> Boolean,
) : ContainerListener {
    private val covered = mutableSetOf<Component>()
    private val previousTarget = mutableMapOf<Component, DropTarget?>()
    private val claimedTarget = mutableMapOf<Component, DropTarget>()

    fun attach(c: Component) {
        if (GraphicsEnvironment.isHeadless()) return
        if (c !in covered) {
            previousTarget[c] = c.dropTarget
            covered += c
            if (c is Container) c.addContainerListener(this)
            c.dropTarget = claim(c)
        } else if (c.dropTarget !== claimedTarget[c]) {
            c.dropTarget = claim(c)
        }
        // Healthy claims short-circuit above but the walk still descends:
        // siblings deeper in the tree may have had their targets replaced.
        if (c is Container) c.components.forEach(::attach)
    }

    fun detach(c: Component) {
        if (covered.remove(c)) {
            c.dropTarget = previousTarget.remove(c)
            claimedTarget.remove(c)
        }
        if (c is Container) {
            c.removeContainerListener(this)
            c.components.forEach(::detach)
        }
    }

    private fun claim(c: Component): DropTarget =
        DropTarget(c, DnDConstants.ACTION_COPY, dropListener, true).also { claimedTarget[c] = it }

    override fun componentAdded(e: ContainerEvent) {
        if (canClaimSubtree()) attach(e.child)
    }

    override fun componentRemoved(e: ContainerEvent) = detach(e.child)
}

// Inverse of the install walk: clears every drop target it spread over the
// subtree and removes the re-attach listeners, so a disposed editor stops
// receiving drops instead of waiting for its component tree to be discarded.
internal fun detachComposerFileDrop(panel: Component, handle: ComposerDropHandle) {
    handle.coverage.detach(panel)
    panel.removeHierarchyListener(handle.hierarchyListener)
}

/** Holds the re-attach listeners so the caller can detach on dispose. */
internal class ComposerDropHandle(val coverage: ComposerDropCoverage, val hierarchyListener: HierarchyListener)

// Highlights the composer card while a file drag is over the chat panel; the
// border doubles as the "this will attach" affordance.
@Composable
internal fun Modifier.composerDropHighlight(highlight: Color, active: Boolean): Modifier = this.then(
    if (active) {
        Modifier.drawBehind {
            drawRoundRect(
                color = highlight,
                style = Stroke(width = 2.dp.toPx()),
                cornerRadius = CornerRadius(7.dp.toPx()),
            )
        }
    } else {
        Modifier
    },
)

// Extracted from the drop handler so the javaFileListFlavor read is testable
// without the IDE application.
internal fun transferableFiles(transferable: Transferable): List<File>? = runCatching {
    @Suppress("UNCHECKED_CAST")
    transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<File>
}.getOrNull()

// A dropped file may live outside the project index (e.g. the desktop), so it
// resolves through a synchronous single-file refresh; directories never attach.
// The refresh requires a write action: legal from this pooled thread, but it
// trips TransactionGuard's "Write-unsafe context!" on the EDT (same constraint
// as the SessionController directory refresh, verified in 243 and 261 bytecode),
// so it must neither move to the EDT nor wrap itself in a read action.
internal fun dropFileToVirtualFile(file: File): VirtualFile? {
    if (file.isDirectory) return null
    return runCatching { LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file) }
        .onFailure { log.warn("Failed to resolve dropped file: ${file.path}", it) }
        .getOrNull()
}
