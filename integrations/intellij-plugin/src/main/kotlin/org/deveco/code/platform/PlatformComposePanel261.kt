package org.deveco.code.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.awt.ComposePanel
import org.deveco.code.session.ui.composer.installComposerPasteDispatcher
import org.jetbrains.jewel.bridge.JewelComposePanel
import javax.swing.JComponent

internal val LocalComposePanel = staticCompositionLocalOf<ComposePanel?> { null }

@OptIn(ExperimentalComposeUiApi::class)
internal fun devEcoComposePanel(content: @Composable () -> Unit): JComponent =
    createDevEcoComposePanel(content, disposeOnRemove = true)

@OptIn(ExperimentalComposeUiApi::class)
internal fun retainedDevEcoComposePanel(content: @Composable () -> Unit): JComponent =
    createDevEcoComposePanel(content, disposeOnRemove = false)

@OptIn(ExperimentalComposeUiApi::class)
private fun createDevEcoComposePanel(content: @Composable () -> Unit, disposeOnRemove: Boolean): JComponent {
    lateinit var composePanel: ComposePanel
    val panel = JewelComposePanel(config = {
        composePanel = this
        isDisposeOnRemove = disposeOnRemove
    }) {
        CompositionLocalProvider(
            LocalDevEcoComposeFocusLost provides false,
            LocalComposePanel provides composePanel,
        ) {
            content()
        }
    }
    installComposerPasteDispatcher(panel)
    return panel
}
