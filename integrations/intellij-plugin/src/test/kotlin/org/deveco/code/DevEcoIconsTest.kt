package org.deveco.code

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.intellij.util.PathUtil
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Surface
import org.jetbrains.skia.svg.SVGDOM
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class DevEcoIconsTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun locateNativeLibrary() {
            // IDE 261 ships Skiko beside its jar; Maven runtimes use the normal loader.
            val directory = File(PathUtil.getJarPathForClass(SVGDOM::class.java)).parentFile
                .resolve("skiko-awt-runtime-all")
            if (directory.isDirectory && System.getProperty("skiko.library.path") == null) {
                System.setProperty("skiko.library.path", directory.absolutePath)
            }
        }
    }

    @Test
    fun `intrinsic size follows display density in both themes`() {
        listOf(false, true).forEach { dark ->
            listOf(1f, 1.25f, 1.5f, 2f).forEach { density ->
                val painter = DevEcoIcons.preload("arrow", dark, density).get(30, TimeUnit.SECONDS)
                assertEquals(Size(16f * density, 16f * density), painter.intrinsicSize)
            }
        }
    }

    @Test
    fun `cache reuses a request and separates themes and densities`() {
        val first = DevEcoIcons.preload("migration-info", true, 1f)
        assertSame(first, DevEcoIcons.preload("migration-info", true, 1f))
        assertNotSame(first, DevEcoIcons.preload("migration-info", false, 1f))
        assertNotSame(first, DevEcoIcons.preload("migration-info", true, 2f))
    }

    @Test
    fun `fixed-size SVG artwork scales to its pixel bounds`() {
        listOf(false, true).forEach { dark ->
            listOf(1f, 1.25f, 1.5f, 2f).forEach { density ->
                val painter = DevEcoIcons.preload("migration-info", dark, density).get(30, TimeUnit.SECONDS)
                val side = (16 * density).toInt()
                val bounds = paintedBounds(painter, side, density)
                assertEquals("$dark at $density", side - 2 * density, bounds.width, 2f)
                assertEquals("$dark at $density", side - 2 * density, bounds.height, 2f)
                assertEquals(bounds.left, bounds.top)
                assertEquals(side - 1 - bounds.right, bounds.left)
            }
        }
    }

    @Test
    fun `sidebar arrow grows with the requested pixel size`() {
        listOf(false, true).forEach { dark ->
            listOf(1f, 1.25f, 1.5f, 2f).forEach { density ->
                val painter = DevEcoIcons.preload("arrow", dark, density).get(30, TimeUnit.SECONDS)
                val side = (16 * density).toInt()
                val bounds = paintedBounds(painter, side, density)
                assertTrue(bounds.width >= side / 2f)
                assertTrue(bounds.width <= side * 0.75f)
            }
        }
    }

    @Test
    fun `twenty pixel session artwork fits a sixteen dp icon slot`() {
        listOf(1f, 2f).forEach { density ->
            val painter = DevEcoIcons.preload("session-new", true, density).get(30, TimeUnit.SECONDS)
            val side = (16 * density).toInt()
            val bounds = paintedBounds(painter, side, density)
            assertEquals(bounds.left, bounds.top)
            assertEquals(side - 1 - bounds.right, bounds.left)
            assertEquals(side - 1 - bounds.bottom, bounds.top)
            assertTrue(bounds.left > 0)
        }
    }

    @Test
    fun `viewbox-only artwork stays visible without a zero intrinsic size`() {
        val painter = DevEcoIcons.preload("test-viewbox", true, 2f).get(30, TimeUnit.SECONDS)
        assertFalse(painter.intrinsicSize == Size.Zero)
        assertEquals(Bounds(0, 0, 31, 31), paintedBounds(painter, 32, 2f))
    }

    private data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Float get() = (right - left + 1).toFloat()
        val height: Float get() = (bottom - top + 1).toFloat()
    }

    private fun paintedBounds(painter: Painter, side: Int, density: Float): Bounds {
        Surface.makeRasterN32Premul(side, side).use { surface ->
            surface.canvas.clear(0)
            CanvasDrawScope().draw(
                Density(density),
                LayoutDirection.Ltr,
                surface.canvas.asComposeCanvas(),
                Size(side.toFloat(), side.toFloat()),
            ) {
                with(painter) { draw(size) }
            }
            Bitmap().use { bitmap ->
                bitmap.allocN32Pixels(side, side)
                assertTrue(surface.readPixels(bitmap, 0, 0))
                val pixels = (0 until side).flatMap { y ->
                    (0 until side).filter { x -> bitmap.getColor(x, y) ushr 24 != 0 }.map { x -> x to y }
                }
                assertTrue("SVG must paint visible pixels", pixels.isNotEmpty())
                return Bounds(
                    pixels.minOf {
                        it.first
                    },
                    pixels.minOf { it.second },
                    pixels.maxOf { it.first },
                    pixels.maxOf { it.second },
                )
            }
        }
    }
}
