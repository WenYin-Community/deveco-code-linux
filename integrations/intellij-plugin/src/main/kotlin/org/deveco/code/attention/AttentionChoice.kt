package org.deveco.code.attention

/**
 * One selectable option rendered as a toast button.
 *
 * [isReject] lets the XML builder keep at least one rejection path when the
 * action budget forces truncation.
 */
internal data class AttentionChoice(val id: String, val label: String, val isReject: Boolean)
