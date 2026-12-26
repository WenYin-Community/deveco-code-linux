package org.deveco.code.session.ledger

internal object ChangeCardLog {
    fun enabled(): Boolean =
        System.getProperty("deveco.changeCard.debug")?.toBooleanStrictOrNull() == true ||
            System.getenv("DEVECO_CHANGE_CARD_DEBUG") == "1"
}
