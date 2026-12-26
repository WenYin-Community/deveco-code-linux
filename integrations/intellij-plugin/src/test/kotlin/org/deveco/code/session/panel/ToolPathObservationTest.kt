package org.deveco.code.session.panel

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteIfExists

internal class ToolPathObservationTest {
    private val root: Path = Files.createTempDirectory("deveco-tool-path-probe")

    @After
    fun cleanUp() {
        Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { runCatching { it.deleteIfExists() } }
        }
    }

    @Test
    fun `command and structured arguments yield bounded path hints`() {
        val target = root.resolve("target.txt").toAbsolutePath().normalize()
        val display = target.toString().replace('\\', '/')
        val hints = toolPathHints(
            buildJsonObject {
                put("cwd", root.toString())
                put(
                    "command",
                    "Set-Content -Path \"$display\" -Value new; " +
                        "Out-File \"$display\"; echo redirected> \"$display\"; " +
                        "python tool.py \"$display\"",
                )
            },
            root.toString(),
        )

        assertTrue(hints.any { turnEvidencePathKey(it.path) == turnEvidencePathKey(display) })
        assertTrue(hints.any { it.path.endsWith("/tool.py") })

        val mcp = toolPathHints(
            buildJsonObject {
                put("filePath", display)
                put("target", root.resolve("mcp.txt").toString())
            },
            null,
        )
        assertTrue(mcp.any { it.kind == ToolPathHintKind.DECLARED && it.path.endsWith("/mcp.txt") })
    }

    @Test
    fun `probe records real before and after without Git or project filters`() {
        val target = root.resolve("probe.txt")
        Files.writeString(target, "old\n")
        val raw = buildJsonObject {
            put("command", "Set-Content -Path \"$target\" -Value new")
        }
        val probe = ToolPathProbe()

        probe.start("s1", "c1", "turn-1", raw, root.toString())
        Files.writeString(target, "new\n")
        val change = probe.finish("s1", "c1").single()

        assertEquals(target.toAbsolutePath().normalize().toString().replace('\\', '/'), change.path)
        assertEquals(ChangeStatus.MODIFIED, change.status)
        assertEquals("old\n", change.before.text)
        assertEquals(ChangeEvidenceSource.PATH_PROBE, change.evidence.source)
        assertEquals(ChangeEvidenceConfidence.TURN_SCOPED, change.evidence.confidence)
        assertEquals(ChangeEvidenceBasis.COMMAND_PATH, change.evidence.basis)
    }

    @Test
    fun `a structured file path is correlated while only a command mention is turn scoped`() {
        val target = root.resolve("declared.txt")
        Files.writeString(target, "a")
        val raw = buildJsonObject {
            put("filePath", target.toString())
        }
        val probe = ToolPathProbe()
        probe.start("s1", "declared", "turn-1", raw, root.toString())
        Files.writeString(target, "b")

        val change = probe.finish("s1", "declared").single()
        assertEquals(ChangeEvidenceConfidence.CORRELATED, change.evidence.confidence)
        assertEquals(ChangeEvidenceBasis.DECLARED_PATH, change.evidence.basis)
    }

    @Test
    fun `windows roots and case aliases normalize without losing the drive separator`() {
        assertEquals("c:/", turnEvidencePathKey("C:\\", caseInsensitive = true))
        assertEquals(
            turnEvidencePathKey("C:\\Work\\A.txt", caseInsensitive = true),
            turnEvidencePathKey("c:/work/a.txt", caseInsensitive = true),
        )
        assertEquals(
            "//server/share/a.txt",
            turnEvidencePathKey("\\\\Server\\Share\\A.txt", caseInsensitive = true),
        )
    }
}
