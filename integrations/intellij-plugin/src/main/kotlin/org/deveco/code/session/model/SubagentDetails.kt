package org.deveco.code.session.model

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
