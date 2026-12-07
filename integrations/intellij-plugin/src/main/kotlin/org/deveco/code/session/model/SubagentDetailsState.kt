package org.deveco.code.session.model

import org.deveco.code.acp.DevEcoHttpApi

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
