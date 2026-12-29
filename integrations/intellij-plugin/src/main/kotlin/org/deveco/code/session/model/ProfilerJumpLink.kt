package org.deveco.code.session.model

import java.net.URI

/**
 * Chat link contract for jumping into a DevEco Studio Profiler lane:
 *
 * `deveco-studio://profiler...`
 *
 * The plugin only recognizes the scheme and host prefix, then forwards the
 * whole URL to the Profiler action that owns parsing and the actual jump.
 */
internal object ProfilerJumpLink {
    const val SCHEME = "deveco-studio"
    const val ACTION_ID = "Profiler.NavigationRequest"
    private const val PREFIX = "$SCHEME://profiler"

    class Target(val url: String)

    fun parse(raw: String): Target? {
        val value = raw.trim().removeSurrounding("<", ">")
        val uri = runCatching { URI(value) }.getOrNull()
        if (uri != null) {
            if (!uri.scheme.equals(SCHEME, ignoreCase = true)) return null
            if (!uri.host.equals("profiler", ignoreCase = true)) return null
            return Target(value)
        }
        // Raw JSON queries are not valid URI strings; validate only the fixed host prefix in that case.
        if (!value.startsWith(PREFIX, ignoreCase = true)) return null
        val next = value.getOrNull(PREFIX.length)
        if (next != null && next != '/' && next != '?' && next != '#') return null
        return Target(value)
    }
}
