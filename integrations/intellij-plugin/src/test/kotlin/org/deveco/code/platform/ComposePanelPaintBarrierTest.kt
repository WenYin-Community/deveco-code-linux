package org.deveco.code.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Container
import java.awt.Graphics2D
import java.awt.image.BufferedImage
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JPanel
import javax.swing.SwingUtilities

class ComposePanelPaintBarrierTest {
    @Test
    fun reentrantChildRemovalInvalidatesSwingPaintTraversalWhenInteropIsBelow() {
        val panel = panelWithReentrantRemoval(interopAboveSkia = false)

        val error = paint(panel)

        assertTrue(error is ArrayIndexOutOfBoundsException)
        assertEquals("No such child: 2", error?.message)
    }

    @Test
    fun reentrantChildRemovalIsSafeWhenInteropIsAboveSkia() {
        val panel = panelWithReentrantRemoval(interopAboveSkia = true)

        assertNull(paint(panel))
        assertEquals(2, panel.componentCount)
    }

    @Test
    fun placementBarrierRunsBeforeEveryChildPaint() {
        val events = mutableListOf<String>()
        val child = object : JPanel() {
            override fun paintComponent(graphics: java.awt.Graphics) {
                events += "paint"
            }
        }
        val barrier = ComposeInteropPlacementBarrier(child) {
            events += "place"
            true
        }
        barrier.setSize(100, 100)
        barrier.doLayout()

        assertNull(paint(barrier))
        assertNull(paint(barrier))
        assertEquals(listOf("place", "paint", "place", "paint"), events)
    }

    @Test
    fun placementBarrierRetriesUntilInteropContainerIsReady() {
        var attempts = 0
        val barrier = ComposeInteropPlacementBarrier(JPanel()) {
            attempts++
            attempts >= 2
        }
        barrier.setSize(100, 100)

        assertNull(paint(barrier))
        assertNull(paint(barrier))
        assertEquals(2, attempts)
    }

    @Test
    fun fieldLookupWalksObjectGraphByType() {
        val interop = SwingInteropContainer()
        val mediator = ComposeSceneMediator(interop)
        val container = ComposeContainer(mediator)
        val panel = FakeComposePanel(container)

        val found = findFieldValue(panel, "ComposeContainer")
            ?.let { findFieldValue(it, "ComposeSceneMediator") }
            ?.let { findFieldValue(it, "SwingInteropContainer") }

        assertSame(interop, found)
    }

    @Test
    fun placementSetsInternalSwingInteropFlag() {
        val interopType = Class.forName("androidx.compose.ui.viewinterop.SwingInteropContainer")
        val constructor = interopType.getConstructor(
            Container::class.java,
            Boolean::class.javaPrimitiveType,
            Function0::class.java,
        )
        lateinit var interop: Any
        SwingUtilities.invokeAndWait {
            interop = constructor.newInstance(JPanel(), false, { Unit })
            val scheduled = AtomicBoolean(false)
            val scheduleUpdate = interopType.getMethod("scheduleUpdate", Function0::class.java)
            scheduleUpdate.invoke(interop, { scheduled.set(true) })
            assertTrue(placeSwingInteropAbove(interop))
            assertTrue(placeSwingInteropAbove(interop))
            assertTrue(scheduled.get())
        }
        val field = interopType.getDeclaredField("placeInteropAbove").apply { isAccessible = true }
        assertTrue(field.getBoolean(interop))
    }

    @Test
    fun placementMovesInteropGroupsAddedAfterFlagWasEnabledBeforeContentPaint() {
        SwingUtilities.invokeAndWait {
            val root = JPanel(null)
            val interopGroups = List(2) { JPanel().apply { setBounds(0, 0, 20, 20) } }
            val content = object : JPanel() {
                override fun paintComponent(graphics: java.awt.Graphics) {
                    interopGroups.forEach(root::remove)
                }
            }.apply { setBounds(0, 0, 20, 20) }
            val implicitContent = JPanel().apply { setBounds(0, 0, 20, 20) }
            root.add(interopGroups[0])
            root.add(interopGroups[1])
            root.add(implicitContent)
            root.add(content)
            root.setSize(100, 100)

            val interopType = Class.forName("androidx.compose.ui.viewinterop.SwingInteropContainer")
            val interop = interopType.getConstructor(
                Container::class.java,
                Boolean::class.javaPrimitiveType,
                Function0::class.java,
            ).newInstance(root, true, { Unit })

            @Suppress("UNCHECKED_CAST")
            val interopComponents = interopType.getDeclaredField("interopComponents").run {
                isAccessible = true
                get(interop) as MutableMap<Container, Any?>
            }
            interopComponents[interopGroups[0]] = null
            interopComponents[interopGroups[1]] = null

            assertTrue(placeSwingInteropAbove(interop))
            assertNull(paint(root))
            assertEquals(listOf(implicitContent, content), root.components.toList())
        }
    }

    private fun panelWithReentrantRemoval(interopAboveSkia: Boolean): JPanel {
        val parent = JPanel(null)
        val interop = List(2) { JPanel().apply { setBounds(0, 0, 20, 20) } }
        val skia = object : JPanel() {
            override fun paintComponent(graphics: java.awt.Graphics) {
                interop.forEach(parent::remove)
            }
        }.apply { setBounds(0, 0, 20, 20) }
        val invisible = JPanel().apply { setBounds(0, 0, 20, 20) }
        if (interopAboveSkia) {
            parent.add(skia)
            parent.add(invisible)
            interop.forEach(parent::add)
        } else {
            interop.forEach(parent::add)
            parent.add(invisible)
            parent.add(skia)
        }
        parent.setSize(100, 100)
        return parent
    }

    private fun paint(component: JPanel): Throwable? {
        val image = BufferedImage(100, 100, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        return try {
            component.paint(graphics)
            null
        } catch (error: Throwable) {
            error
        } finally {
            (graphics as Graphics2D).dispose()
        }
    }
}

private class FakeComposePanel(val composeContainer: ComposeContainer)

private class ComposeContainer(val mediator: ComposeSceneMediator)

private class ComposeSceneMediator(val interopContainer: SwingInteropContainer)

private class SwingInteropContainer
