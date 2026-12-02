package org.deveco.code.attention

import com.intellij.util.messages.Topic

/** Project-level bus used by [org.deveco.code.session.SessionController] to report prompts. */
internal fun interface SessionAttentionListener {
    fun onAttention(request: AttentionRequest)
}

internal val SESSION_ATTENTION_TOPIC: Topic<SessionAttentionListener> = Topic.create(
    "DevEco Session Attention",
    SessionAttentionListener::class.java,
)

/** Fired when a permission/elicitation request is no longer pending. */
internal fun interface SessionAttentionClearedListener {
    fun onCleared(requestId: String)
}

internal val SESSION_ATTENTION_CLEARED_TOPIC: Topic<SessionAttentionClearedListener> = Topic.create(
    "DevEco Session Attention Cleared",
    SessionAttentionClearedListener::class.java,
)
