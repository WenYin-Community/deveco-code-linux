package org.deveco.code.session.ui.composer

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for ModelSelector helpers: token-limit formatting and
 * [DropdownPositionProvider] placement.
 */
class ModelSelectorPositionTest {

    private val window = IntSize(800, 600)
    private val content = IntSize(100, 40)
    private val modelPopupContent = IntSize(586, 300)
    private val ltr = LayoutDirection.Ltr

    private fun position(
        anchor: IntRect,
        endAligned: Boolean = false,
        flipOnOverflow: Boolean = false,
        preferBelow: Boolean = false,
        windowSize: IntSize = window,
    ): IntOffset = DropdownPositionProvider(endAligned, flipOnOverflow, preferBelow)
        .calculatePosition(anchor, windowSize, ltr, content)

    @Test
    fun testDefaultOpensAboveAnchorAtLeftEdge() {
        assertEquals(
            IntOffset(10, 18),
            position(IntRect(10, 60, 50, 80)),
        )
    }

    @Test
    fun testDefaultClampsNegativeXToZero() {
        assertEquals(IntOffset(0, 18), position(IntRect(-5, 60, 50, 80)))
    }

    @Test
    fun testDefaultToleratesClippingAboveTheScreen() {
        // Documented behavior: without flipOnOverflow the popup may clip when
        // there is no room above the anchor — y stays negative.
        assertEquals(IntOffset(10, -22), position(IntRect(10, 20, 50, 40)))
    }

    @Test
    fun testEndAlignedAlignsPopupRightEdgeWithAnchor() {
        assertEquals(IntOffset(100, 18), position(IntRect(10, 60, 200, 80), endAligned = true))
    }

    @Test
    fun testFlipOnOverflowKeepsPopupAboveWhenThereIsRoom() {
        assertEquals(IntOffset(10, 18), position(IntRect(10, 60, 50, 80), flipOnOverflow = true))
    }

    @Test
    fun testFlipOnOverflowDropsBelowAnchorWhenAboveWouldClip() {
        // anchor bottom = 40, so below-placement y = 40 + 2px gap.
        assertEquals(IntOffset(10, 42), position(IntRect(10, 20, 50, 40), flipOnOverflow = true))
    }

    @Test
    fun testFlipOnOverflowClampsXIntoTheWindow() {
        assertEquals(
            IntOffset(20, 18),
            position(IntRect(150, 60, 200, 80), flipOnOverflow = true, windowSize = IntSize(120, 600)),
        )
    }

    @Test
    fun testEndAlignedWithFlipClampsBothEdges() {
        assertEquals(
            IntOffset(20, 42),
            position(
                IntRect(150, 20, 200, 40),
                endAligned = true,
                flipOnOverflow = true,
                windowSize = IntSize(120, 600),
            ),
        )
    }

    @Test
    fun testModelDetailsStayOnTheRightWhenTheFullTooltipFits() {
        assertEquals(false, modelDetailsOpenOnLeft(614, 1200, listWidth = 332, detailsExtent = 254))
    }

    @Test
    fun testModelDetailsFlipLeftOnlyWhenRightSpaceIsInsufficient() {
        assertEquals(true, modelDetailsOpenOnLeft(615, 1200, listWidth = 332, detailsExtent = 254))
    }

    @Test
    fun testModelDetailsUseTheClampedListPositionNearTheRightEdge() {
        assertEquals(true, modelDetailsOpenOnLeft(1300, 1200, listWidth = 332, detailsExtent = 254))
    }

    @Test
    fun testModelPopupSideUsesTheListHeight() {
        assertEquals(true, modelPopupPlacesAbove(anchorTop = 302, listHeight = 300))
        assertEquals(false, modelPopupPlacesAbove(anchorTop = 301, listHeight = 300))
    }

    @Test
    fun testModelPopupSideDoesNotUseDetailsHeight() {
        assertEquals(true, modelPopupPlacesAbove(anchorTop = 200, listHeight = 160))
    }

    @Test
    fun testModelTooltipKeepsTheListFixedWhenDetailsOpenOnTheLeft() {
        assertEquals(
            IntOffset(614, 198),
            ModelSelectorPositionProvider(
                listWidth = 332,
                detailsExtent = 254,
                detailsOnLeft = true,
            ).calculatePosition(
                IntRect(900, 500, 1232, 520),
                IntSize(1200, 800),
                ltr,
                modelPopupContent,
            ),
        )
    }

    @Test
    fun testModelTooltipKeepsTheListFixedWhenDetailsOpenOnTheRight() {
        assertEquals(
            IntOffset(500, 198),
            ModelSelectorPositionProvider(
                listWidth = 332,
                detailsExtent = 254,
                detailsOnLeft = false,
            ).calculatePosition(
                IntRect(500, 500, 600, 520),
                IntSize(1200, 800),
                ltr,
                modelPopupContent,
            ),
        )
    }

    @Test
    fun testModelListStaysFixedWhenDetailsOpenAbove() {
        val anchor = IntRect(500, 500, 600, 520)
        val provider = ModelSelectorPositionProvider(listWidth = 332, listHeight = 160, placeAbove = true)
        val withoutDetails = provider.calculatePosition(
            anchor,
            IntSize(1200, 800),
            ltr,
            IntSize(332, 160),
        )
        val withDetails = provider.calculatePosition(
            anchor,
            IntSize(1200, 800),
            ltr,
            IntSize(586, 300),
        )

        assertEquals(withoutDetails.y, withDetails.y)
    }

    @Test
    fun testModelListDoesNotMoveWhenTallerDetailsClipAbove() {
        val anchor = IntRect(500, 200, 600, 220)
        val provider = ModelSelectorPositionProvider(listWidth = 332, listHeight = 160, placeAbove = true)
        val withoutDetails = provider.calculatePosition(
            anchor,
            IntSize(1200, 800),
            ltr,
            IntSize(332, 160),
        )
        val withDetails = provider.calculatePosition(
            anchor,
            IntSize(1200, 800),
            ltr,
            IntSize(586, 300),
        )

        assertEquals(IntOffset(500, 38), withoutDetails)
        assertEquals(IntOffset(500, 38), withDetails)
    }

    @Test
    fun testModelPopupUsesContentHeightBeforeTheListIsMeasured() {
        val provider = ModelSelectorPositionProvider(listWidth = 332)

        assertEquals(
            IntOffset(500, 198),
            provider.calculatePosition(
                IntRect(500, 500, 600, 520),
                IntSize(1200, 800),
                ltr,
                modelPopupContent,
            ),
        )
    }

    @Test
    fun testModelListStaysFixedWhenDetailsOpenBelow() {
        val anchor = IntRect(500, 100, 600, 120)
        val provider = ModelSelectorPositionProvider(listWidth = 332, placeAbove = false)
        val withoutDetails = provider.calculatePosition(
            anchor,
            IntSize(1200, 800),
            ltr,
            IntSize(332, 160),
        )
        val withDetails = provider.calculatePosition(
            anchor,
            IntSize(1200, 800),
            ltr,
            IntSize(586, 300),
        )

        assertEquals(withoutDetails.y, withDetails.y)
        assertEquals(anchor.bottom + 2, withDetails.y)
    }

    @Test
    fun testPreferBelowStillFlipsAboveWhenBottomWouldClip() {
        assertEquals(
            IntOffset(10, 42),
            position(IntRect(10, 20, 50, 40), flipOnOverflow = true, preferBelow = true),
        )
        assertEquals(
            IntOffset(10, 518),
            position(
                IntRect(10, 560, 50, 580),
                flipOnOverflow = true,
                preferBelow = true,
            ),
        )
    }

    @Test
    fun tokenLimitsUseHumanFriendlyBinaryAndDecimalUnits() {
        assertEquals("1M", formatTokenLimit(1_000_000))
        assertEquals("1M", formatTokenLimit(1_048_576))
        assertEquals("384K", formatTokenLimit(384_000))
        assertEquals("384K", formatTokenLimit(393_216))
        assertEquals("128K", formatTokenLimit(131_072))
        assertEquals("1.5M", formatTokenLimit(1_500_000))
        assertEquals("512", formatTokenLimit(512))
        assertEquals(null, formatTokenLimit(0))
    }
}
