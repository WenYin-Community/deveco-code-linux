package org.deveco.code.session.model

internal data class SessionLifecycleState(
    val started: Boolean = false,
    val phase: SessionPhase = SessionPhase.NEW,
    val hasAttachedEditor: Boolean = false,
    internal val onIdle: (() -> Unit)? = null,
) {
    val isStarted: Boolean get() = started

    val isLoaded: Boolean get() = phase == SessionPhase.READY

    val isHeadless: Boolean get() = !hasAttachedEditor

    val isDisposed: Boolean get() = phase == SessionPhase.DISPOSED
}

internal data class IdleCallbackClaim(val state: SessionLifecycleState, val callback: (() -> Unit)?)

/**
 * Claims the headless idle callback exactly once.
 *
 * The callback means "the first turn finished while detached", so a second
 * Settled must not run it again; reattach and dispose drop it instead.
 */
internal fun SessionLifecycleState.claimIdleCallback(): IdleCallbackClaim {
    if (isDisposed || hasAttachedEditor || onIdle == null) return IdleCallbackClaim(this, null)
    return IdleCallbackClaim(copy(onIdle = null), onIdle)
}

internal enum class SessionPhase {
    NEW,
    LOADING,
    READY,
    FAILED,
    DISPOSED,
}
