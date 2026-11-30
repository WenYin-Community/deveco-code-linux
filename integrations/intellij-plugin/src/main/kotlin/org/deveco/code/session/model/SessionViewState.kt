package org.deveco.code.session.model

internal data class SessionViewState(
    val anchorMessageId: String?,
    val firstVisibleItemIndex: Int,
    val firstVisibleItemOffset: Int,
    val followTail: Boolean,
    val expandedThoughts: Map<String, Boolean>,
    val expandedTools: Map<String, Boolean>,
    val previewFilePath: String?,
    val previewLine: Int?,
    val previewOffset: Int?,
    val previewLimit: Int?,
    val previewProportion: Float,
) {
    companion object {
        fun initial() = SessionViewState(
            anchorMessageId = null,
            firstVisibleItemIndex = 0,
            firstVisibleItemOffset = 0,
            followTail = true,
            expandedThoughts = emptyMap(),
            expandedTools = emptyMap(),
            previewFilePath = null,
            previewLine = null,
            previewOffset = null,
            previewLimit = null,
            previewProportion = 0f,
        )
    }
}

internal data class SessionViewportState(
    val anchorMessageId: String?,
    val firstVisibleItemIndex: Int,
    val firstVisibleItemOffset: Int,
    val followTail: Boolean,
)
