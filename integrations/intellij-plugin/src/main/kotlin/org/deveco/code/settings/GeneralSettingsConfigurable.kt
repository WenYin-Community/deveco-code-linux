package org.deveco.code.settings

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.ui.TitledSeparator
import com.intellij.ui.components.JBCheckBox
import com.intellij.util.ui.UIUtil
import org.deveco.code.MyMessageBundle
import org.deveco.code.attention.AttentionSettings
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Insets
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.io.IOException
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.JTextArea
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
        const val DEFAULT_WRAP_WIDTH = 480
        const val MIN_WRAP_WIDTH = 80
    }

    private var runningModeButtons: List<JRadioButton>? = null
    private var analyticsCheckbox: JBCheckBox? = null
    private var improvementCheckbox: JBCheckBox? = null
    private var suggestionsCheckbox: JBCheckBox? = null
    private var attentionModeButtons: List<JRadioButton>? = null
    private var panel: JPanel? = null

    // Baseline the improvement checkbox is compared against for isModified: the
    // authoritative account consent when known, else the pending choice or off.
    private var improvementBaseline = false

    override fun getDisplayName(): String = MyMessageBundle.message("settings.general.displayName")

    override fun createComponent(): JComponent {
        val runningMode = RunningPromptMode.entries.map { mode ->
            JRadioButton(mode.toString()).apply { alignmentX = JPanel.LEFT_ALIGNMENT }
        }
        ButtonGroup().apply { runningMode.forEach(::add) }
        val analytics = JBCheckBox(MyMessageBundle.message("settings.privacy.stats.title"))
        val improvement = JBCheckBox(MyMessageBundle.message("settings.privacy.improvement.title"))
        val suggestions = JBCheckBox(MyMessageBundle.message("settings.suggestions.enabled"))
        // Keep the pre-December layout: radio buttons read more naturally than a
        // dropdown for the three long notification labels.
        val attentionMode = AttentionMode.entries.map { mode ->
            JRadioButton(mode.toString()).apply { alignmentX = JPanel.LEFT_ALIGNMENT }
        }
        ButtonGroup().apply { attentionMode.forEach(::add) }

        runningModeButtons = runningMode
        analyticsCheckbox = analytics
        improvementCheckbox = improvement
        suggestionsCheckbox = suggestions
        attentionModeButtons = attentionMode
        panel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = EmptyBorder(0, 0, 0, 0)
            add(sectionTitle(MyMessageBundle.message("settings.task.tools.title")))
            add(Box.createVerticalStrut(10))
            runningMode.forEach(::add)
            add(descriptionLabel(MyMessageBundle.message("settings.runningPrompt.description")))
            add(Box.createVerticalStrut(16))
            add(sectionTitle(MyMessageBundle.message("settings.privacy.data.collection.title")))
            add(Box.createVerticalStrut(10))
            add(analytics.apply { alignmentX = JPanel.LEFT_ALIGNMENT })
            add(descriptionLabel(MyMessageBundle.message("settings.privacy.stats.description")))
            add(Box.createVerticalStrut(10))
            add(improvement.apply { alignmentX = JPanel.LEFT_ALIGNMENT })
            add(descriptionLabel(MyMessageBundle.message("settings.privacy.improvement.description")))
            add(Box.createVerticalStrut(16))
            add(sectionTitle(MyMessageBundle.message("settings.attention.title")))
            add(Box.createVerticalStrut(10))
            attentionMode.forEach(::add)
            add(descriptionLabel(MyMessageBundle.message("settings.attention.mode.description")))
            add(Box.createVerticalStrut(16))
            add(sectionTitle(MyMessageBundle.message("settings.suggestions.title")))
            add(Box.createVerticalStrut(10))
            add(suggestions.apply { alignmentX = JPanel.LEFT_ALIGNMENT })
            add(descriptionLabel(MyMessageBundle.message("settings.suggestions.description")))
            add(Box.createVerticalGlue())
        }
        reset()
        return panel as JComponent
    }

    override fun isModified(): Boolean {
        val runningMode = selectedRunningMode()
        val analytics = analyticsCheckbox ?: return false
        val improvement = improvementCheckbox ?: return false
        val suggestions = suggestionsCheckbox ?: return false
        return runningMode != ComposerSettingsStore.readRunningPromptMode() ||
            analytics.isSelected != PrivacySettingsStore.readAnalyticsEnabled() ||
            improvement.isSelected != improvementBaseline ||
            suggestions.isSelected != SuggestedPromptsSettingsStore.isEnabled() ||
            selectedAttentionMode() != attentionModeFor(AttentionSettings.getInstance())
    }

    override fun apply() {
        selectedRunningMode()?.let { ComposerSettingsStore.writeRunningPromptMode(it) }
        val analytics = analyticsCheckbox ?: return
        val improvement = improvementCheckbox ?: return
        val suggestions = suggestionsCheckbox ?: return
        val suggestionEnabled = suggestions.isSelected
        if (suggestionEnabled != SuggestedPromptsSettingsStore.isEnabled()) {
            SuggestedPromptsSettingsStore.writeEnabled(suggestionEnabled)
            // Keep already-open sessions in sync: turning the switch off clears any
            // capsule shown, turning it on requests a capsule for the current reply.
            ApplicationManager.getApplication().messageBus
                .syncPublisher(SUGGESTED_PROMPTS_SETTINGS_TOPIC)
                .onSuggestedPromptsEnabledChanged(suggestionEnabled)
        }
        try {
            PrivacySettingsStore.writeAnalyticsEnabled(analytics.isSelected)
        } catch (e: IOException) {
            throw ConfigurationException("Failed to save privacy settings: ${e.message}")
        }
        // The improvement checkbox is account-scoped consent, force-written to the file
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
                    improvementCheckbox?.isSelected = previousBaseline
                    improvementBaseline = previousBaseline
                    notifyImprovementWriteFailed()
                }
            }
        }
        selectedAttentionMode()?.let(::applyAttentionMode)
    }

    override fun reset() {
        val runningMode = ComposerSettingsStore.readRunningPromptMode()
        runningModeButtons?.getOrNull(runningMode.ordinal)?.isSelected = true
        analyticsCheckbox?.isSelected = PrivacySettingsStore.readAnalyticsEnabled()
        improvementBaseline = effectiveImprovement(ImprovementConsentSync.cachedState())
        improvementCheckbox?.isSelected = improvementBaseline
        suggestionsCheckbox?.isSelected = SuggestedPromptsSettingsStore.isEnabled()
        attentionModeButtons?.getOrNull(attentionModeFor(AttentionSettings.getInstance()).ordinal)?.isSelected = true
        refreshImprovementAsync()
    }

    override fun disposeUIResources() {
        runningModeButtons = null
        analyticsCheckbox = null
        improvementCheckbox = null
        suggestionsCheckbox = null
        attentionModeButtons = null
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

    /** Pulls the authoritative consent off the EDT and updates an untouched checkbox. */
    private fun refreshImprovementAsync() {
        val baselineAtRequest = improvementBaseline
        val genAtRequest = ImprovementConsentSync.currentGeneration()
        ApplicationManager.getApplication().executeOnPooledThread {
            val fresh = ImprovementConsentSync.refresh()
            ApplicationManager.getApplication().invokeLater {
                val checkbox = improvementCheckbox ?: return@invokeLater
                if (checkbox.isSelected != baselineAtRequest) return@invokeLater
                // A newer write landed since this read: don't let a stale read revert it.
                if (genAtRequest != ImprovementConsentSync.currentGeneration()) return@invokeLater
                val value = effectiveImprovement(fresh)
                improvementBaseline = value
                checkbox.isSelected = value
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

    private fun sectionTitle(text: String): TitledSeparator = TitledSeparator(text).apply {
        alignmentX = JPanel.LEFT_ALIGNMENT
        maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    private fun descriptionLabel(text: String): JTextArea = WrappingDescription(text).apply {
        border = EmptyBorder(0, 24, 0, 8)
        font = UIUtil.getLabelFont()
        foreground = UIUtil.getContextHelpForeground()
    }

    private fun selectedRunningMode(): RunningPromptMode? =
        runningModeButtons?.indexOfFirst { it.isSelected }?.takeIf { it >= 0 }
            ?.let { RunningPromptMode.entries.getOrNull(it) }

    private fun selectedAttentionMode(): AttentionMode? =
        attentionModeButtons?.indexOfFirst { it.isSelected }?.takeIf { it >= 0 }
            ?.let { AttentionMode.entries.getOrNull(it) }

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
        ALWAYS("settings.attention.mode.always"),
        UNFOCUSED("settings.attention.mode.unfocused"),
        ;

        override fun toString(): String = MyMessageBundle.message(labelKey)
    }
}
