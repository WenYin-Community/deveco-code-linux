package org.deveco.code.session.panel

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.session.SessionController
import org.deveco.code.session.editor.SessionEditorRegistry
import org.deveco.code.session.model.SessionViewState
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.ui.SessionScreen
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys

/**
 * Side chat (§13): a forked, independent conversation rendered with the very
 * same stack as the main chat — [SessionController] + [SessionScreen] — so the
 * composer, attachments, `@`/`/` popups, model/mode selectors, permissions and
 * Todo dock behave identically instead of drifting into a simplified copy.
 *
 * It deliberately does **not** create a `SessionVirtualFile` or register with
 * `SessionEditorRegistry`: the main chat is a single editor tab by design, and a
 * second file would be mistaken for a split/dock clone (§13.2).
 */
@Composable
internal fun SideChatView(
    project: Project,
    owner: SessionController,
    controllers: SideChatControllers,
    tabState: PanelTabState,
    onTabState: ((PanelTabState) -> PanelTabState) -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenPanelView: (PanelTabType, String?) -> Unit = { _, _ -> },
    // File rows in this side chat open the panel's per-file tabs through the
    // shared path-resolving route (see openFilePanelTab).
    onOpenFileTab: (ToolFileLocation) -> Unit = {},
    // Whether an OS file drag is over the panel host; the composer shows the
    // same drop affordance as the main chat.
    dragOverHighlight: Boolean = false,
    // Delete confirmed, waiting for the backend: non-interactive until it settles.
    closing: Boolean = false,
) {
    if (closing) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                MyMessageBundle.message("panel.sidechat.closing"),
                color = DevEcoTheme.muted,
                fontSize = 12.sp,
            )
        }
        return
    }
    val sessionId = tabState.sideChatSessionId
    if (sessionId == null) {
        var attempt by remember(controllers) { mutableStateOf(0) }
        var creationFailed by remember(controllers) { mutableStateOf(false) }
        // Keyed by the owning session too: a main-session switch must not write
        // a fork made for the old owner into the new owner's tab state.
        val ownerSessionId = owner.sessionId
        LaunchedEffect(project, controllers, ownerSessionId, attempt) {
            var forked: Pair<String, Int?>? = null
            try {
                val created = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { project.getService(AcpClientService::class.java).forkSession(ownerSessionId) }
                        .onFailure { log.warn("panel: side chat session creation failed", it) }
                        .getOrNull()
                        ?.also { forked = it }
                }
                creationFailed = created == null
                if (created != null) {
                    // The state machine drops writes for a tab that no longer
                    // exists; the transform not running means nobody will ever
                    // claim this fork, so it must not survive as an orphan.
                    var written = false
                    onTabState {
                        written = true
                        it.copy(
                            sideChatSessionId = created.first,
                            sideChatInheritedMessages = created.second,
                        )
                    }
                    if (!written) discardFork(project, created.first)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                // The tab closed (or the owner switched) while the fork was in
                // flight: the branch exists server-side but no tab claims it.
                forked?.let {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { discardFork(project, it.first) }
                }
                throw cancelled
            }
        }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    MyMessageBundle.message(if (creationFailed) "panel.sidechat.create.failed" else "panel.sidechat.creating"),
                    color = DevEcoTheme.muted,
                    fontSize = 12.sp,
                )
                if (creationFailed) {
                    Spacer(Modifier.height(12.dp))
                    PanelTextButton(MyMessageBundle.message("panel.sidechat.retry")) { attempt++ }
                }
            }
        }
        return
    }
    // A side chat never transfers its controller to the main chat: switching
    // back to the owner would otherwise create a second controller for this id.
    val registry = project.getService(SessionEditorRegistry::class.java)
    if (registry.editors().any { it.sessionFile.sessionId == sessionId }) {
        SideChatInMain()
        return
    }
    SideChatSession(project, owner, controllers, sessionId, tabState, onTabState, onOpenUrl, onOpenPanelView, onOpenFileTab, dragOverHighlight)
}

@Composable
private fun SideChatInMain() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(MyMessageBundle.message("panel.sidechat.elsewhere"), color = DevEcoTheme.foreground, fontSize = 13.sp)
            Spacer(Modifier.height(6.dp))
            Text(MyMessageBundle.message("panel.sidechat.elsewhere.hint"), color = DevEcoTheme.muted, fontSize = 12.sp)
        }
    }
}

/**
 * One live side conversation. The controller is owned by the panel host, not by
 * this composition, so switching tabs or collapsing the panel keeps the turn
 * running (§13.3); only closing the tab disposes it.
 */
@Composable
private fun SideChatSession(
    project: Project,
    owner: SessionController,
    controllers: SideChatControllers,
    sessionId: String,
    tabState: PanelTabState,
    onTabState: ((PanelTabState) -> PanelTabState) -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenPanelView: (PanelTabType, String?) -> Unit = { _, _ -> },
    onOpenFileTab: (ToolFileLocation) -> Unit = {},
    dragOverHighlight: Boolean = false,
) {
    val attachToken = remember(sessionId) { Any() }
    val controller = remember(sessionId, attachToken) {
        if (controllers.isDisposed) {
            null
        } else {
            controllers.acquire(owner.sessionId, sessionId, tabState.sideChatInheritedMessages, attachToken)
        }
    }
    if (controller == null) {
        Box(Modifier.fillMaxSize())
        return
    }
    DisposableEffect(controller, onTabState) {
        val callback: (Int) -> Unit = { count ->
            onTabState { state -> state.copy(sideChatInheritedMessages = count) }
        }
        controller.onInheritedMessagesKnown = callback
        onDispose {
            if (controller.onInheritedMessagesKnown === callback) {
                controller.onInheritedMessagesKnown = null
            }
        }
    }
    val store = controllers.store(sessionId)
    DisposableEffect(sessionId, attachToken) {
        onDispose { controllers.detach(sessionId, attachToken) }
    }
    Column(Modifier.fillMaxSize()) {
        // The welcome hero becomes the side-chat identity block instead of the
        // product "Let's build" hero, so an empty side chat never reads as a
        // second main chat (v8.4). Once the first message lands the list takes
        // over and the hero collapses, exactly like the main chat.
        SessionScreen(
            project = project,
            controller = controller,
            restoredStateProvider = {
                SessionViewState.initial().copy(
                    anchorMessageId = tabState.anchorMessageId,
                    firstVisibleItemIndex = tabState.firstVisibleItemIndex,
                    firstVisibleItemOffset = tabState.firstVisibleItemOffset,
                    followTail = tabState.followTail,
                )
            },
            currentDraft = tabState.draft,
            // Side-chat file rows open per-file panel tabs exactly like the
            // main chat's, through the caller's path-resolving route; the
            // IDE editor stays one hop away via the tab's open-in-IDE action.
            onOpenFile = onOpenFileTab,
            onOpenPanelView = onOpenPanelView,
            onOpenUrl = onOpenUrl,
            onViewportChanged = { viewport ->
                onTabState {
                    it.copy(
                        anchorMessageId = viewport.anchorMessageId,
                        firstVisibleItemIndex = viewport.firstVisibleItemIndex,
                        firstVisibleItemOffset = viewport.firstVisibleItemOffset,
                        followTail = viewport.followTail,
                    )
                }
            },
            onDraftChanged = { draft -> onTabState { it.copy(draft = draft) } },
            turnChangesByPromptOrdinal = store?.turnChangesByPromptOrdinal ?: emptyMap(),
            rightPanelVisible = true,
            dragOverHighlight = dragOverHighlight,
            welcomeHero = { modifier -> SideChatWelcomeHero(modifier) },
            // Side chat keeps the composer at the bottom even on its welcome
            // page; only the main chat centers the composer with the hero.
            centerComposerOnWelcome = false,
            allowMessageFork = false,
        )
    }
}

/**
 * Side-chat welcome block, shown where the main chat shows "Let's build".
 * Says what this is and that the main chat is untouched.
 */
@Composable
private fun SideChatWelcomeHero(modifier: Modifier) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            key = DevEcoIcons.iconKey("panel-sidechat"),
            contentDescription = null,
            modifier = Modifier.size(28.dp),
            tint = DevEcoTheme.accent.copy(alpha = 0.9f),
        )
        Spacer(Modifier.height(14.dp))
        Text(
            MyMessageBundle.message("panel.sidechat.hero.title"),
            color = DevEcoTheme.foreground,
            fontSize = 22.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            MyMessageBundle.message("panel.sidechat.hero.subtitle"),
            color = DevEcoTheme.foreground.copy(alpha = 0.8f),
            fontSize = 13.sp,
            lineHeight = 19.sp,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            maxLines = 2,
        )
    }
}

private val log = Logger.getInstance("org.deveco.code.session.panel.SideChatView")

/** Best-effort delete of a fork whose tab or owner disappeared mid-creation. */
private suspend fun discardFork(project: Project, sessionId: String) {
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching {
            val service = project.getService(AcpClientService::class.java)
            runCatching { service.cancelSession(sessionId) }
            service.deleteSession(sessionId)
            org.deveco.code.session.SessionStorage.deleteLocalSession(project, sessionId)
        }.onFailure { log.warn("panel: orphaned side chat cleanup failed for $sessionId", it) }
    }
}
