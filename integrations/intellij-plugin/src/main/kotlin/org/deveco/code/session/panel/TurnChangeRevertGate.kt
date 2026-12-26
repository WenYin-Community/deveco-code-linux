package org.deveco.code.session.panel

/**
 * A row that may enter the change card: a ledger-confirmed, complete text
 * modification whose chain and versions can be restored as part of the turn.
 * Binary, discontinuous, moved and legacy unmanaged rows stay out of the card.
 */
internal fun ChangeEntry.isTurnCardEntry(): Boolean =
    ledgerManaged && ledgerReversible && hasReversibleSides() && !binary && !historyDiscontinuous && !isMove
