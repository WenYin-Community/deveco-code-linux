package org.deveco.code.settings

import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.util.IconLoader
import com.intellij.ui.JBColor
import com.intellij.ui.TitledSeparator
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.UIUtil
import org.deveco.code.MyMessageBundle
import org.deveco.code.attention.AttentionSettings
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.LayoutManager
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.io.IOException
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.JToggleButton
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.border.EmptyBorder

/**
 * "General" settings page under the "AI" node: task behavior, privacy
 * collection switches, and desktop notification mode.
 *
 * Running-prompt mode is an IDE-level composer preference. Privacy checkboxes
 * persist into DevEco Code's `state/kv.json` via
 * [PrivacySettingsStore], so the CLI subprocess honors them without a
 * restart. Defaults match the CLI: analytics enabled, tool improvement disabled.
 */
class GeneralSettingsConfigurable : Configurable {
    private companion object {
        const val CONTROL_RIGHT_INSET = 12
        const val DEFAULT_WRAP_WIDTH = 480
        const val MIN_WRAP_WIDTH = 80
    }

    private var runningModeSelector: RunningPromptModeSelector? = null
    private var attentionModeSelector: SettingsDropdownSelector<AttentionMode>? = null
    private var analyticsSwitch: SettingsSwitch? = null
    private var improvementSwitch: SettingsSwitch? = null
    private var panel: JPanel? = null
    private var improvementBaseline = false

    override fun getDisplayName(): String = MyMessageBundle.message("settings.general.displayName")

    override fun createComponent(): JComponent {
        val runningMode = RunningPromptModeSelector().apply {
            mode = ComposerSettingsStore.readRunningPromptMode()
            accessibleContext.accessibleName = MyMessageBundle.message("settings.runningPrompt.title")
        }
        val analytics = SettingsSwitch().apply {
            accessibleContext.accessibleName = MyMessageBundle.message("settings.privacy.stats.title")
        }
        val improvement = SettingsSwitch().apply {
            accessibleContext.accessibleName = MyMessageBundle.message("settings.privacy.improvement.title")
        }
        val attentionMode = SettingsDropdownSelector(
            options = AttentionMode.entries,
            initialValue = attentionModeFor(AttentionSettings.getInstance()),
            optionLabel = { it.toString() },
        ).apply {
            accessibleContext.accessibleName = MyMessageBundle.message("settings.attention.title")
        }
        runningModeSelector = runningMode
        attentionModeSelector = attentionMode
        analyticsSwitch = analytics
        improvementSwitch = improvement
        panel = SettingsContentPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = EmptyBorder(0, 0, 0, 0)
            add(
                TitledSeparator(MyMessageBundle.message("settings.task.tools.title")).apply {
                    alignmentX = JPanel.LEFT_ALIGNMENT
                    maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
                },
            )
            add(Box.createVerticalStrut(10))
            add(runningPromptCard(runningMode))
            add(Box.createVerticalStrut(18))
            add(
                TitledSeparator(MyMessageBundle.message("settings.privacy.data.collection.title")).apply {
                    alignmentX = JPanel.LEFT_ALIGNMENT
                    maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
                },
            )
            add(Box.createVerticalStrut(10))
            add(
                settingRow(
                    AllIcons.Actions.Report,
                    MyMessageBundle.message("settings.privacy.stats.title"),
                    MyMessageBundle.message("settings.privacy.stats.description"),
                    analytics,
                ),
            )
            add(
                settingRow(
                    AllIcons.General.ExternalTools,
                    MyMessageBundle.message("settings.privacy.improvement.title"),
                    MyMessageBundle.message("settings.privacy.improvement.description"),
                    improvement,
                ),
            )
            add(Box.createVerticalStrut(16))
            add(
                TitledSeparator(MyMessageBundle.message("settings.attention.title")).apply {
                    alignmentX = JPanel.LEFT_ALIGNMENT
                    maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
                },
            )
            add(Box.createVerticalStrut(10))
            add(
                settingRow(
                    AllIcons.Toolwindows.Notifications,
                    MyMessageBundle.message("settings.attention.mode.title"),
                    MyMessageBundle.message("settings.attention.mode.description"),
                    attentionMode,
                ),
            )
            add(Box.createVerticalGlue())
        }
        reset()
        return panel as JComponent
    }

    override fun isModified(): Boolean {
        val runningMode = runningModeSelector
        if (runningMode != null && runningMode.mode != ComposerSettingsStore.readRunningPromptMode()) return true
        val attentionMode = attentionModeSelector
        if (attentionMode != null &&
            attentionMode.value != attentionModeFor(AttentionSettings.getInstance())
        ) {
            return true
        }
        val analytics = analyticsSwitch ?: return false
        val improvement = improvementSwitch ?: return false
        return analytics.isSelected != PrivacySettingsStore.readAnalyticsEnabled() ||
            improvement.isSelected != improvementBaseline
    }

    override fun apply() {
        runningModeSelector?.let { ComposerSettingsStore.writeRunningPromptMode(it.mode) }
        attentionModeSelector?.let { applyAttentionMode(it.value) }
        val analytics = analyticsSwitch ?: return
        val improvement = improvementSwitch ?: return
        try {
            PrivacySettingsStore.writeAnalyticsEnabled(analytics.isSelected)
        } catch (e: IOException) {
            throw ConfigurationException("Failed to save privacy settings: ${e.message}")
        }
        // The improvement switch is account-scoped consent, force-written to the file
        // the backend reads (no kv.json), serialized latest-wins. Reflect the choice
        // optimistically, but roll back and notify on a failed write so a privacy switch
        // never silently pretends to have changed. A signed-out choice is persisted as
        // pending and applied on the next backend connect.
        val previousBaseline = improvementBaseline
        val granted = improvement.isSelected
        improvementBaseline = granted
        ImprovementConsentSync.push(granted) { result, gen ->
            if (result == ImprovementConsentSync.PushResult.FAILED) {
                ApplicationManager.getApplication().invokeLater {
                    // Only the latest operation may roll back; a newer successful apply
                    // supersedes this failure and must not be reverted by its callback.
                    if (gen != ImprovementConsentSync.currentGeneration()) return@invokeLater
                    improvementSwitch?.isSelected = previousBaseline
                    improvementBaseline = previousBaseline
                    notifyImprovementWriteFailed()
                }
            }
        }
    }

    override fun reset() {
        runningModeSelector?.mode = ComposerSettingsStore.readRunningPromptMode()
        attentionModeSelector?.value = attentionModeFor(AttentionSettings.getInstance())
        analyticsSwitch?.isSelected = PrivacySettingsStore.readAnalyticsEnabled()
        improvementBaseline = effectiveImprovement(ImprovementConsentSync.cachedState())
        improvementSwitch?.isSelected = improvementBaseline
        refreshImprovementAsync()
    }

    override fun disposeUIResources() {
        runningModeSelector = null
        attentionModeSelector = null
        analyticsSwitch = null
        improvementSwitch = null
        panel = null
    }

    /**
     * The improvement switch's effective state: the account consent when signed
     * in (undecided counts as off, matching the CLI's default-off gate); when
     * signed out, the pending choice the user made, else off.
     */
    private fun effectiveImprovement(state: ImprovementConsentSync.ConsentState?): Boolean =
        if (state != null && state.loggedIn) {
            state.consent == "granted"
        } else {
            ImprovementConsentSync.pendingChoice() ?: false
        }

    /** Pulls the authoritative consent off the EDT and updates an untouched switch. */
    private fun refreshImprovementAsync() {
        val baselineAtRequest = improvementBaseline
        val genAtRequest = ImprovementConsentSync.currentGeneration()
        ApplicationManager.getApplication().executeOnPooledThread {
            val fresh = ImprovementConsentSync.refresh()
            ApplicationManager.getApplication().invokeLater {
                val toggle = improvementSwitch ?: return@invokeLater
                if (toggle.isSelected != baselineAtRequest) return@invokeLater
                // A newer write landed since this read: don't let a stale read revert it.
                if (genAtRequest != ImprovementConsentSync.currentGeneration()) return@invokeLater
                val value = effectiveImprovement(fresh)
                improvementBaseline = value
                toggle.isSelected = value
            }
        }
    }

    private fun notifyImprovementWriteFailed() {
        NotificationGroupManager.getInstance()
            .getNotificationGroup("DevEco Code Notifications")
            .createNotification(
                MyMessageBundle.message("settings.privacy.improvement.writeFailed"),
                NotificationType.WARNING,
            )
            .notify(null)
    }

    private fun runningPromptCard(selector: RunningPromptModeSelector): JComponent {
        val icon = JLabel(
            IconLoader.getIcon(
                if (JBColor.isBright()) "/icons/send-light.svg" else "/icons/send-dark.svg",
                GeneralSettingsConfigurable::class.java,
            ),
        ).apply {
            horizontalAlignment = JLabel.CENTER
            verticalAlignment = JLabel.CENTER
            preferredSize = Dimension(18, 18)
            maximumSize = preferredSize
            minimumSize = preferredSize
        }
        val text = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(
                JBLabel(MyMessageBundle.message("settings.runningPrompt.title")).apply {
                    font = font.deriveFont(font.style or Font.BOLD, font.size + 1f)
                    alignmentX = JPanel.LEFT_ALIGNMENT
                },
            )
            add(Box.createVerticalStrut(3))
            add(
                WrappingDescription(MyMessageBundle.message("settings.runningPrompt.description")).apply {
                    foreground = JBColor.namedColor("Label.infoForeground", 0x6C707E)
                },
            )
        }
        return SettingsRowPanel(GridBagLayout()).apply {
            isOpaque = false
            border = EmptyBorder(14, 10, 14, 0)
            alignmentX = JPanel.LEFT_ALIGNMENT
            val constraints = GridBagConstraints().apply {
                gridy = 0
                anchor = GridBagConstraints.WEST
            }
            constraints.gridx = 0
            add(icon, constraints)
            constraints.gridx = 1
            constraints.weightx = 1.0
            constraints.fill = GridBagConstraints.HORIZONTAL
            constraints.insets = Insets(0, 14, 0, 14)
            add(text, constraints)
            constraints.gridx = 2
            constraints.weightx = 0.0
            constraints.anchor = GridBagConstraints.EAST
            constraints.fill = GridBagConstraints.NONE
            constraints.insets = Insets(0, 0, 0, CONTROL_RIGHT_INSET)
            add(selector, constraints)
        }
    }

    private fun settingRow(icon: Icon, title: String, description: String, control: JComponent): JComponent {
        val iconLabel = JLabel(icon).apply {
            horizontalAlignment = JLabel.CENTER
            verticalAlignment = JLabel.CENTER
            preferredSize = Dimension(18, 18)
            maximumSize = preferredSize
            minimumSize = preferredSize
        }
        val text = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(
                JBLabel(title).apply {
                    font = font.deriveFont(font.style or Font.BOLD, font.size + 1f)
                    alignmentX = JPanel.LEFT_ALIGNMENT
                },
            )
            add(Box.createVerticalStrut(3))
            add(
                WrappingDescription(description).apply {
                    foreground = JBColor.namedColor("Label.infoForeground", 0x6C707E)
                },
            )
        }
        return SettingsRowPanel(GridBagLayout()).apply {
            isOpaque = false
            border = EmptyBorder(10, 10, 10, 0)
            alignmentX = JPanel.LEFT_ALIGNMENT
            val constraints = GridBagConstraints().apply {
                gridy = 0
                anchor = GridBagConstraints.WEST
            }
            constraints.gridx = 0
            add(iconLabel, constraints)
            constraints.gridx = 1
            constraints.weightx = 1.0
            constraints.fill = GridBagConstraints.HORIZONTAL
            constraints.insets = Insets(0, 14, 0, 14)
            add(text, constraints)
            constraints.gridx = 2
            constraints.weightx = 0.0
            constraints.anchor = GridBagConstraints.EAST
            constraints.fill = GridBagConstraints.NONE
            constraints.insets = Insets(0, 0, 0, CONTROL_RIGHT_INSET)
            add(control, constraints)
        }
    }

    private class SettingsContentPanel :
        JPanel(),
        Scrollable {
        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

        override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = 16

        override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
            if (orientation == SwingConstants.VERTICAL) visibleRect.height else visibleRect.width

        override fun getScrollableTracksViewportWidth(): Boolean = true

        override fun getScrollableTracksViewportHeight(): Boolean = false
    }

    private class SettingsRowPanel(layout: LayoutManager) : JPanel(layout) {
        override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    private class WrappingDescription(text: String) : JTextArea(text) {
        private val measure = JTextArea(text).apply {
            lineWrap = true
            wrapStyleWord = true
            isEditable = false
            isOpaque = false
            border = null
            margin = Insets(0, 0, 0, 0)
        }
        private var measuredWidth = -1
        private var measuredHeight = 0
        private var lastResizeWidth = -1

        init {
            lineWrap = true
            wrapStyleWord = true
            isEditable = false
            isOpaque = false
            isFocusable = false
            border = null
            margin = Insets(0, 0, 0, 0)
            cursor = Cursor.getDefaultCursor()
            font = UIUtil.getLabelFont()
            measure.font = font
            alignmentX = JPanel.LEFT_ALIGNMENT
            addComponentListener(
                object : ComponentAdapter() {
                    override fun componentResized(e: ComponentEvent) {
                        if (width == lastResizeWidth) return
                        lastResizeWidth = width
                        measuredWidth = -1
                        revalidate()
                    }
                },
            )
        }

        override fun getPreferredSize(): Dimension {
            val width = textWidth()
            if (width != measuredWidth) {
                measure.font = font
                measure.setSize(width, Int.MAX_VALUE)
                measuredHeight = measure.preferredSize.height
                measuredWidth = width
            }
            return Dimension(0, measuredHeight)
        }

        override fun getMinimumSize(): Dimension = Dimension(0, preferredSize.height)

        override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)

        private fun textWidth(): Int {
            val availableWidth = parent?.width?.takeIf { it > 0 } ?: DEFAULT_WRAP_WIDTH
            return (availableWidth - insets.left - insets.right).coerceAtLeast(MIN_WRAP_WIDTH)
        }
    }

    private fun attentionModeFor(settings: AttentionSettings): AttentionMode = when {
        !settings.enabled -> AttentionMode.NEVER
        settings.suppressWhenFocused -> AttentionMode.UNFOCUSED
        else -> AttentionMode.ALWAYS
    }

    private fun applyAttentionMode(mode: AttentionMode) {
        val settings = AttentionSettings.getInstance()
        when (mode) {
            AttentionMode.NEVER -> {
                settings.setEnabled(false)
                settings.setSuppressWhenFocused(false)
            }

            AttentionMode.UNFOCUSED -> {
                settings.setEnabled(true)
                settings.setSuppressWhenFocused(true)
            }

            AttentionMode.ALWAYS -> {
                settings.setEnabled(true)
                settings.setSuppressWhenFocused(false)
            }
        }
    }

    private enum class AttentionMode(private val labelKey: String) {
        NEVER("settings.attention.mode.never"),
        UNFOCUSED("settings.attention.mode.unfocused"),
        ALWAYS("settings.attention.mode.always"),
        ;

        override fun toString(): String = MyMessageBundle.message(labelKey)
    }

    private class SettingsSwitch : JToggleButton() {
        init {
            isOpaque = false
            isContentAreaFilled = false
            isBorderPainted = false
            isFocusPainted = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            preferredSize = Dimension(42, 24)
            minimumSize = preferredSize
            maximumSize = preferredSize
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val track = when {
                !isEnabled -> JBColor(0xE3E5E8, 0x44474D)
                isSelected -> JBColor.namedColor("Component.accentColor", 0x3574F0)
                else -> JBColor(0xCED2D8, 0x555960)
            }
            g2.color = track
            g2.fillRoundRect(0, 0, width - 1, height - 1, height, height)
            val knobSize = height - 6
            val knobX = if (isSelected) width - knobSize - 3 else 3
            g2.color = if (isEnabled) JBColor(0xFFFFFF, 0xF4F5F7) else JBColor(0xF5F5F5, 0x73767C)
            g2.fillOval(knobX, 3, knobSize, knobSize)
            g2.dispose()
        }
    }
}
