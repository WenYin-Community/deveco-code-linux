package org.deveco.code.session.panel

import com.intellij.ide.util.PropertiesComponent

/**
 * Application-wide memory of the latest explicit project-files tree choice.
 * Tabs with an explicit value keep their own state; this only supplies the
 * default for tabs that have not recorded one yet.
 */
internal object ProjectFilesTreeStore {
    internal const val VISIBLE_KEY = "deveco.panel.projectFilesTreeVisible"

    fun read(): Boolean = PropertiesComponent.getInstance().getValue(VISIBLE_KEY)?.toBooleanStrictOrNull() ?: true

    fun write(visible: Boolean) {
        PropertiesComponent.getInstance().setValue(VISIBLE_KEY, visible.toString())
    }
}
