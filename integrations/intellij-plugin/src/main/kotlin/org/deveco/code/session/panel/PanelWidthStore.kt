package org.deveco.code.session.panel

import com.intellij.ide.util.PropertiesComponent

/**
 * Application-wide memory of the extension panel width (conversation's
 * splitter proportion), shared by every conversation in this IDE.
 * [PanelState.proportion] is still persisted per session for state-shape
 * compatibility, but this store is the source of truth when a panel is
 * restored or opened.
 */
internal object PanelWidthStore {
    internal const val PROPORTION_KEY = "deveco.panel.conversationProportion"

    fun read(): Float {
        val stored = PropertiesComponent.getInstance().getValue(PROPORTION_KEY)?.toFloatOrNull()
        if (stored == null || !stored.isFinite()) return PanelMetrics.DEFAULT_PROPORTION
        return stored.coerceIn(PanelMetrics.MIN_PROPORTION, PanelMetrics.MAX_PROPORTION)
    }

    fun write(proportion: Float) {
        if (!proportion.isFinite()) return
        val clamped = proportion.coerceIn(PanelMetrics.MIN_PROPORTION, PanelMetrics.MAX_PROPORTION)
        PropertiesComponent.getInstance().setValue(PROPORTION_KEY, clamped.toString())
    }

}

/** Mirrors the globally remembered width into a panel snapshot used for layout. */
internal fun PanelState.withRememberedWidth(): PanelState = copy(proportion = PanelWidthStore.read())
