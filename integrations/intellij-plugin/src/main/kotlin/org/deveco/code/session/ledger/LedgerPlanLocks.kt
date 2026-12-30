package org.deveco.code.session.ledger

import java.nio.file.Path

internal data class LockedLedgerPlan<T>(val value: T, val locks: PathMutationLocks.HeldLock) : AutoCloseable {
    override fun close() {
        locks.close()
    }
}

internal object LedgerPlanLocks {
    fun <T> acquire(initial: T, paths: (T) -> Collection<Path>, reread: () -> T): LockedLedgerPlan<T> {
        var candidate = initial
        repeat(3) {
            val held = PathMutationLocks.hold(paths(candidate))
            val locked = reread()
            if (
                paths(locked).map(PathMutationLocks::normalizeKey).toSet() ==
                paths(candidate).map(PathMutationLocks::normalizeKey).toSet()
            ) {
                return LockedLedgerPlan(locked, held)
            }
            held.close()
            candidate = locked
        }
        throw LedgerPathLocked("ledger restore plan")
    }
}
