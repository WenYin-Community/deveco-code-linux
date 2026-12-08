package org.deveco.code.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.awt.ComposePanel
import org.deveco.code.session.ui.composer.installComposerPasteDispatcher
import org.jetbrains.jewel.bridge.JewelComposePanel
import javax.swing.JComponent

internal val LocalComposePanel = staticCompositionLocalOf<ComposePanel?> { null }

internal fun devEcoComposePanel(content: @Composable () -> Unit): JComponent {
    lateinit var composePanel: ComposePanel
    val panel = JewelComposePanel(config = { composePanel = this }) {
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
