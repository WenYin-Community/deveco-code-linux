package org.deveco.code.attention

/**
 * Maximum number of live desktop notifications per backend.
 *
 * Completion and error notifications are never closed by the host, so without a
 * bound the ledgers (`pending`/`retired`/`targets` and the native entries) grow
 * for the whole IDE session. Evicting the oldest notification closes it, which
 * releases the JVM and native side together.
 *
 * 256 is far above what either notification center shows (Windows keeps 20 per
 * app; macOS only shows recent notifications), so a user never loses one they
 * could still see.
 */
internal const val MAX_LIVE_TOASTS = 256
