package org.deveco.code.session.panel

import com.intellij.ide.util.PropertiesComponent
import com.intellij.testFramework.LightPlatformTestCase

class PanelWidthStoreTest : LightPlatformTestCase() {
    override fun setUp() {
        super.setUp()
        PropertiesComponent.getInstance().unsetValue(PanelWidthStore.PROPORTION_KEY)
    }

    override fun tearDown() {
        PropertiesComponent.getInstance().unsetValue(PanelWidthStore.PROPORTION_KEY)
        super.tearDown()
    }

    fun testDefaultsToConfiguredProportion() {
        assertEquals(PanelMetrics.DEFAULT_PROPORTION, PanelWidthStore.read(), 0.0001f)
    }

    fun testLatestWrittenWidthWins() {
        PanelWidthStore.write(0.64f)
        assertEquals(0.64f, PanelWidthStore.read(), 0.0001f)

        PanelWidthStore.write(0.42f)
        assertEquals(0.42f, PanelWidthStore.read(), 0.0001f)
    }

    fun testOutOfRangeWidthIsClamped() {
        PanelWidthStore.write(0.05f)
        assertEquals(PanelMetrics.MIN_PROPORTION, PanelWidthStore.read(), 0.0001f)

        PanelWidthStore.write(0.95f)
        assertEquals(PanelMetrics.MAX_PROPORTION, PanelWidthStore.read(), 0.0001f)
    }

    fun testCorruptStoredValueFallsBackToDefault() {
        PropertiesComponent.getInstance().setValue(PanelWidthStore.PROPORTION_KEY, "not-a-number")
        assertEquals(PanelMetrics.DEFAULT_PROPORTION, PanelWidthStore.read(), 0.0001f)

        PropertiesComponent.getInstance().setValue(PanelWidthStore.PROPORTION_KEY, "NaN")
        assertEquals(PanelMetrics.DEFAULT_PROPORTION, PanelWidthStore.read(), 0.0001f)
    }

    fun testNonFiniteWriteKeepsLastGoodWidth() {
        PanelWidthStore.write(0.6f)
        PanelWidthStore.write(Float.NaN)
        PanelWidthStore.write(Float.POSITIVE_INFINITY)

        assertEquals(0.6f, PanelWidthStore.read(), 0.0001f)
    }

    fun testRememberedWidthOverridesPerSessionSnapshot() {
        PanelWidthStore.write(0.68f)

        val restored = PanelState(opened = true, proportion = 0.55f).withRememberedWidth()

        assertEquals(0.68f, restored.proportion, 0.0001f)
    }
}
