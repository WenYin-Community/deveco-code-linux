package org.deveco.code

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.intellij.util.concurrency.AppExecutorUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.decodeToSvgPainter
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.icon.IconKey
import org.jetbrains.jewel.ui.icon.PathIconKey
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

object DevEcoIcons {
    private val isDark: Boolean get() = DevEcoTheme.panel.luminance() < 0.5f
    private val loaderClass: Class<*> get() = DevEcoIcons::class.java

    private data class PainterKey(val path: String, val density: Float)

    private val painters = ConcurrentHashMap<PainterKey, CompletableFuture<Painter>>()

    private fun cacheKey(name: String, dark: Boolean): String =
        "$name-${if (dark) "dark" else "light"}"

    private fun painterFuture(key: PainterKey): CompletableFuture<Painter> =
        painters.computeIfAbsent(key) {
            CompletableFuture.supplyAsync(
                { loadPainter(key) },
                AppExecutorUtil.getAppExecutorService(),
            )
        }

    @OptIn(ExperimentalResourceApi::class)
    private fun loadPainter(key: PainterKey): Painter {
        val stream = loaderClass.getResourceAsStream("/icons/${key.path}.svg")
            ?: error("Icon resource not found: /icons/${key.path}.svg")
        return stream.use { it.readBytes() }.decodeToSvgPainter(Density(key.density))
    }

    /** Startup warms at 1x; composition requests its actual density without blocking the EDT. */
    fun preload(name: String, dark: Boolean, density: Float = 1f): CompletableFuture<Painter> =
        painterFuture(PainterKey(cacheKey(name, dark), density))

    fun preloadFirstScreen() {
        listOf(
            "arrow",
            "skill",
            "model",
            "migration-info",
            "session-stop",
            "session-delete",
            "session-more",
            "session-new",
            "session-normal-unread",
            "session-normal-read",
            "session-abnormal-unread",
            "session-abnormal-read",
        ).forEach { name ->
            preload(name, dark = true)
            preload(name, dark = false)
        }
    }

    @Composable
    fun painter(name: String): Painter? {
        val dark = isDark
        val request = PainterKey(cacheKey(name, dark), LocalDensity.current.density)
        // Reset the displayed painter as well as its producer when theme or density changes.
        return key(request) {
            produceState(
                initialValue = runCatching { painters[request]?.getNow(null) }.getOrNull(),
            ) {
                value = withContext(Dispatchers.IO) {
                    try {
                        painterFuture(request).get()
                    } catch (_: Exception) {
                        null
                    }
                }
            }.value
        }
    }

    @Composable
    fun iconKey(name: String, ext: String = "svg"): IconKey {
        val dark = isDark
        return remember(name, dark, ext) {
            val variant = if (dark) "dark" else "light"
            PathIconKey("/icons/$name-$variant.$ext", loaderClass)
        }
    }
}

@Composable
fun DevEcoIcon(
    name: String,
    contentDescription: String? = null,
    modifier: Modifier = Modifier,
    tint: Color = Color.Unspecified,
) {
    val painter = DevEcoIcons.painter(name)
    if (painter != null) {
        Icon(
            painter = painter,
            contentDescription = contentDescription,
            modifier = modifier,
            tint = tint,
        )
    } else {
        Spacer(modifier)
    }
}
