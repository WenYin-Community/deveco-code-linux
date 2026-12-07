package org.deveco.code.settings

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.ui.JBColor
import com.intellij.ui.TitledSeparator
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import org.deveco.code.MyMessageBundle
import org.deveco.code.attention.AttentionSettings
import java.awt.Dimension
import java.io.IOException
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.border.EmptyBorder

/**
 * "General" settings page under the "AI" node: privacy collection switches and
 * the desktop notification mode.
 *
 * The analytics checkbox persists into DevEco Code's `state/kv.json` via
 * [PrivacySettingsStore]. The improvement checkbox is account-scoped consent:
 * [ImprovementConsentSync] writes it directly to `state/improvement-consent.json`
 * (the file the backend reads), and the displayed state prefers that authoritative
 * account consent. The host installer embeds this very panel, so both entry points
 * share the linkage.
 */
class GeneralSettingsConfigurable : Configurable {
    private var analyticsCheckbox: JBCheckBox? = null
    private var improvementCheckbox: JBCheckBox? = null
    private var attentionModeButtons: List<JRadioButton>? = null
    private var panel: JPanel? = null

    // Baseline the improvement checkbox is compared against for isModified: the
    // authoritative account consent when known, else the pending choice or off.
    private var improvementBaseline = false

    override fun getDisplayName(): String = MyMessageBundle.message("settings.general.displayName")

    override fun createComponent(): JComponent {
        val analytics = JBCheckBox(MyMessageBundle.message("settings.privacy.stats.title"))
        val improvement = JBCheckBox(MyMessageBundle.message("settings.privacy.improvement.title"))
        // Radio buttons instead of a combo box: the three labels are long, and a
        // combo stretched to its widest option (or clipped it) while its fixed
        // height sat taller than the surrounding checkbox rows.
        val attentionMode =
            listOf(
                JRadioButton(MyMessageBundle.message("settings.attention.mode.never")),
                JRadioButton(MyMessageBundle.message("settings.attention.mode.unfocused")),
                JRadioButton(MyMessageBundle.message("settings.attention.mode.always")),
            ).onEach { it.alignmentX = JPanel.LEFT_ALIGNMENT }
        ButtonGroup().apply { attentionMode.forEach(::add) }
        analyticsCheckbox = analytics
        improvementCheckbox = improvement
        attentionModeButtons = attentionMode
        panel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = EmptyBorder(0, 0, 0, 0)
            add(
                TitledSeparator(MyMessageBundle.message("settings.privacy.data.collection.title")).apply {
                    alignmentX = JPanel.LEFT_ALIGNMENT
                    maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
                },
            )
            add(Box.createVerticalStrut(10))
            add(
                analytics.apply {
                    alignmentX = JPanel.LEFT_ALIGNMENT
                },
            )
            add(descriptionLabel(MyMessageBundle.message("settings.privacy.stats.description")))
            add(Box.createVerticalStrut(10))
            add(
                improvement.apply {
                    alignmentX = JPanel.LEFT_ALIGNMENT
                },
            )
            add(descriptionLabel(MyMessageBundle.message("settings.privacy.improvement.description")))
            add(Box.createVerticalStrut(16))
            add(
                TitledSeparator(MyMessageBundle.message("settings.attention.title")).apply {
                    alignmentX = JPanel.LEFT_ALIGNMENT
                    maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
                },
            )
            add(Box.createVerticalStrut(10))
            attentionMode.forEach(::add)
            add(descriptionLabel(MyMessageBundle.message("settings.attention.mode.description")))
            add(Box.createVerticalGlue())
        }
        reset()
        return panel as JComponent
    }

    override fun isModified(): Boolean {
        val analytics = analyticsCheckbox ?: return false
        val improvement = improvementCheckbox ?: return false
        val settings = AttentionSettings.getInstance()
        return analytics.isSelected != PrivacySettingsStore.readAnalyticsEnabled() ||
            improvement.isSelected != improvementBaseline ||
            selectedMode() != modeFor(settings)
    }

    override fun apply() {
        val analytics = analyticsCheckbox ?: return
        val improvement = improvementCheckbox ?: return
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
                    improvementCheckbox?.isSelected = previousBaseline
                    improvementBaseline = previousBaseline
                    notifyImprovementWriteFailed()
                }
            }
        }
        val settings = AttentionSettings.getInstance()
        when (selectedMode()) {
            MODE_NEVER -> {
                settings.setEnabled(false)
                settings.setSuppressWhenFocused(false)
            }

            MODE_UNFOCUSED -> {
                settings.setEnabled(true)
                settings.setSuppressWhenFocused(true)
            }

            MODE_ALWAYS -> {
                settings.setEnabled(true)
                settings.setSuppressWhenFocused(false)
            }
        }
    }

    override fun reset() {
        analyticsCheckbox?.isSelected = PrivacySettingsStore.readAnalyticsEnabled()
        improvementBaseline = effectiveImprovement(ImprovementConsentSync.cachedState())
        improvementCheckbox?.isSelected = improvementBaseline
        attentionModeButtons?.getOrNull(modeFor(AttentionSettings.getInstance()))?.isSelected = true
        refreshImprovementAsync()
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

    override fun disposeUIResources() {
        analyticsCheckbox = null
        improvementCheckbox = null
        attentionModeButtons = null
        panel = null
    }

    private fun selectedMode(): Int? = attentionModeButtons?.indexOfFirst { it.isSelected }?.takeIf { it >= 0 }

    private fun modeFor(settings: AttentionSettings): Int = when {
        !settings.enabled -> MODE_NEVER
        settings.suppressWhenFocused -> MODE_UNFOCUSED
        else -> MODE_ALWAYS
    }

    private companion object {
        const val MODE_NEVER = 0
        const val MODE_UNFOCUSED = 1
        const val MODE_ALWAYS = 2
    }

    private fun descriptionLabel(text: String): JBLabel = JBLabel(text).apply {
        alignmentX = JPanel.LEFT_ALIGNMENT
        foreground = JBColor.GRAY
        border = EmptyBorder(0, 24, 0, 8)
    }
}
