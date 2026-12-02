package org.deveco.code.attention

/** What a toast activation asks the IDE to do. */
internal sealed interface AttentionAction {
    /** Body click: just open the session. */
    data object Open : AttentionAction

    /** A permission button: answer with this ACP option id. */
    data class Answer(val optionId: String) : AttentionAction
}
