/**
 * Isolates Compose's internal scroll-config APIs (LocalScrollConfig/ScrollConfig) used for exact
 * LazyColumn wheel-margin parity. Signatures were checked against platform targets 243 and 261;
 * re-audit them on platform/Compose upgrades.
 */
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package org.deveco.code.session.ui.selection

import androidx.compose.foundation.gestures.LocalScrollConfig
import androidx.compose.foundation.gestures.ScrollConfig
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize

/** Opaque handle for Compose's internal scroll configuration. */
internal class SelectionScrollConfig internal constructor(internal val delegate: ScrollConfig) {
    fun listViewport(listViewportSize: () -> IntSize): ListViewportScrollConfig =
        ListViewportScrollConfig(delegate, listViewportSize)
}

@Composable
internal fun currentSelectionScrollConfig(): SelectionScrollConfig {
    val current = LocalScrollConfig.current
    return remember(current) { SelectionScrollConfig(current) }
}

@Composable
internal fun ProvideSelectionScrollConfig(config: SelectionScrollConfig, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalScrollConfig provides config.delegate, content = content)
}

@Composable
internal fun ProvideSelectionScrollConfig(config: ListViewportScrollConfig, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalScrollConfig provides config, content = content)
}

/** Substitutes the LazyColumn viewport so margin wheel deltas match its native scrollable pixel distance. */
internal class ListViewportScrollConfig(
    private val delegate: ScrollConfig,
    private val listViewportSize: () -> IntSize,
) : ScrollConfig by delegate {
    override fun Density.calculateMouseWheelScroll(event: PointerEvent, bounds: IntSize): Offset {
        val listViewport = listViewportSize()
        val effectiveViewport = if (listViewport.width > 0 && listViewport.height > 0) listViewport else bounds
        return delegateWheelScroll(delegate, this, event, effectiveViewport)
    }
}

private fun delegateWheelScroll(config: ScrollConfig, density: Density, event: PointerEvent, bounds: IntSize): Offset =
    with(config) { density.calculateMouseWheelScroll(event, bounds) }
