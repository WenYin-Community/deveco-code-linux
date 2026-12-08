package org.deveco.code.settings

import com.intellij.testFramework.LightPlatformTestCase

class ComposerSettingsStoreTest : LightPlatformTestCase() {

    override fun setUp() {
        super.setUp()
        ComposerSettingsStore.clearForTest()
    }

    override fun tearDown() {
        ComposerSettingsStore.clearForTest()
        super.tearDown()
    }

    fun testDefaultsToQueue() {
        assertEquals(RunningPromptMode.QUEUE, ComposerSettingsStore.readRunningPromptMode())
    }

    fun testRoundTripsInterject() {
        ComposerSettingsStore.writeRunningPromptMode(RunningPromptMode.INTERJECT)

        assertEquals(RunningPromptMode.INTERJECT, ComposerSettingsStore.readRunningPromptMode())
    }

    fun testRoundTripsQueueAfterInterject() {
        ComposerSettingsStore.writeRunningPromptMode(RunningPromptMode.INTERJECT)
        ComposerSettingsStore.writeRunningPromptMode(RunningPromptMode.QUEUE)

        assertEquals(RunningPromptMode.QUEUE, ComposerSettingsStore.readRunningPromptMode())
    }
}
