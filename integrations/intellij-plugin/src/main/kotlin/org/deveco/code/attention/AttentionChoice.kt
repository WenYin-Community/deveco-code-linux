package org.deveco.code.attention

/**
 * One action rendered as a toast button.
 *
 * [isReject] lets the XML builder keep at least one rejection path when the
 * action budget forces truncation. Permission buttons answer with [id] unless
 * the caller explicitly supplies an open-session action.
 */
internal data class AttentionChoice(
    val id: String,
    val label: String,
    val isReject: Boolean,
    val action: AttentionAction,
) {
    constructor(id: String, label: String, isReject: Boolean) :
        this(id, label, isReject, AttentionAction.Answer(id))
}
