package org.deveco.code.session.panel

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteIfExists

/**
 * Runs real commands on the current Windows host and feeds their exact paths
 * through the production before/after probe. IntelliJ VFS delivery itself is
 * covered by attribution/merge tests; this suite verifies the command forms,
 * actual file outcomes and probe evidence without a running IDE.
 */
internal class ToolPathwaysIntegrationTest {
    private val root: Path = Files.createTempDirectory("deveco-change-pathways").toAbsolutePath().normalize()

    @After
    fun cleanUp() {
        Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { runCatching { it.deleteIfExists() } }
        }
    }

    @Test
    fun `PowerShell Set-Content and Out-File are observed`() {
        assumeTrue(windows())
        val setContent = root.resolve("set-content.txt")
        runCommand(
            listOf("powershell", "-NoProfile", "-Command", "Set-Content -Path '$setContent' -Value 'set'"),
            "Set-Content -Path \"$setContent\" -Value 'set'",
            setContent,
            ChangeStatus.ADDED,
        )

        val outFile = root.resolve("out-file.txt")
        runCommand(
            listOf("powershell", "-NoProfile", "-Command", "'out' | Out-File -FilePath '$outFile'"),
            "'out' | Out-File -FilePath \"$outFile\"",
            outFile,
            ChangeStatus.ADDED,
        )
    }

    @Test
    fun `cmd redirection and PowerShell deletion are observed`() {
        assumeTrue(windows())
        val redirected = root.resolve("redirected.txt")
        runCommand(
            listOf("cmd.exe", "/d", "/c", "echo redirected> \"$redirected\""),
            "echo redirected> \"$redirected\"",
            redirected,
            ChangeStatus.ADDED,
        )

        val deleted = root.resolve("delete-me.txt")
        Files.writeString(deleted, "gone\n")
        runCommand(
            listOf("powershell", "-NoProfile", "-Command", "Remove-Item -LiteralPath '$deleted'"),
            "Remove-Item -LiteralPath \"$deleted\"",
            deleted,
            ChangeStatus.DELETED,
        )
    }

    @Test
    fun `python and node scripts with explicit output paths are observed`() {
        val python = executable("python")
        val node = executable("node")
        assumeTrue(python && node)

        val pythonScript = root.resolve("write.py")
        Files.writeString(
            pythonScript,
            "import pathlib, sys\npathlib.Path(sys.argv[1]).write_text('python\\n', encoding='utf-8')\n",
        )
        val pythonOut = root.resolve("python-out.txt")
        runCommand(
            listOf("python", pythonScript.toString(), pythonOut.toString()),
            "python \"$pythonScript\" \"$pythonOut\"",
            pythonOut,
            ChangeStatus.ADDED,
        )

        val nodeScript = root.resolve("write.js")
        Files.writeString(
            nodeScript,
            "require('fs').writeFileSync(process.argv[2], 'node\\n')\n",
        )
        val nodeOut = root.resolve("node-out.txt")
        runCommand(
            listOf("node", nodeScript.toString(), nodeOut.toString()),
            "node \"$nodeScript\" \"$nodeOut\"",
            nodeOut,
            ChangeStatus.ADDED,
        )
    }

    @Test
    fun `sed modifies the named file and ignored files are not filtered by the probe`() {
        assumeTrue(executable("sed"))
        val target = root.resolve(".ignored-output.txt")
        Files.writeString(target, "old\n")
        runCommand(
            listOf("sed", "-i", "s/old/new/", target.toString()),
            "sed -i s/old/new/ \"$target\"",
            target,
            ChangeStatus.MODIFIED,
        )
        assertEquals("new\n", Files.readString(target))
    }

    @Test
    fun `git mv produces the actual deleted and added paths`() {
        assumeTrue(executable("git"))
        val source = root.resolve("old.txt")
        val target = root.resolve("new.txt")
        Files.writeString(source, "same\n")
        run(listOf("git", "init"), root)
        run(listOf("git", "add", "old.txt"), root)
        run(
            listOf("git", "-c", "user.name=Test", "-c", "user.email=test@example.invalid", "commit", "-m", "initial"),
            root,
        )

        val probe = ToolPathProbe()
        val raw = buildJsonObject {
            put("cwd", root.toString())
            put("command", "git mv \"old.txt\" \"new.txt\"")
        }
        probe.start("s1", "git-mv", "turn-1", raw, root.toString())
        run(listOf("git", "mv", "old.txt", "new.txt"), root)
        val changes = probe.finish("s1", "git-mv").associateBy { Path.of(it.path).fileName.toString() }

        assertEquals(ChangeStatus.DELETED, changes.getValue("old.txt").status)
        assertEquals(ChangeStatus.ADDED, changes.getValue("new.txt").status)
    }

    @Test
    fun `a mock MCP tool with a declared path is correlated independently of its tool name`() {
        val target = root.resolve("mock-mcp.txt")
        Files.writeString(target, "before\n")
        val probe = ToolPathProbe()
        val raw = buildJsonObject {
            put("server", "local-mock-mcp")
            put(
                "arguments",
                buildJsonObject {
                    put("filePath", target.toString())
                },
            )
        }
        probe.start("s1", "mcp-call", "turn-1", raw, root.toString())
        Files.writeString(target, "after\n")
        val change = probe.finish("s1", "mcp-call").single()

        assertEquals(ChangeStatus.MODIFIED, change.status)
        assertEquals(ChangeEvidenceSource.PATH_PROBE, change.evidence.source)
        assertEquals(ChangeEvidenceConfidence.CORRELATED, change.evidence.confidence)
        assertEquals(ChangeEvidenceBasis.DECLARED_PATH, change.evidence.basis)
    }

    @Test
    fun `an ignored file in a Git repository is still recorded by the path probe`() {
        assumeTrue(windows())
        run(listOf("git", "init"), root)
        Files.writeString(root.resolve(".gitignore"), "ignored.txt\n")
        val target = root.resolve("ignored.txt")
        runCommand(
            listOf("powershell", "-NoProfile", "-Command", "Set-Content -Path '$target' -Value 'ignored'"),
            "Set-Content -Path \"$target\" -Value 'ignored'",
            target,
            ChangeStatus.ADDED,
        )
    }

    @Test
    fun `repeated writes keep one net observation and both call evidence records`() {
        assumeTrue(windows())
        val target = root.resolve("repeat.txt")
        Files.writeString(target, "zero\n")
        val observer = TurnWorkspaceObserver()
        val probe = ToolPathProbe()
        listOf("one", "two").forEachIndexed { index, value ->
            val callId = "repeat-$index"
            val command = "Set-Content -Path \"$target\" -Value '$value'"
            probe.start(
                "s1",
                callId,
                "turn-1",
                buildJsonObject {
                    put("command", command)
                },
                root.toString(),
            )
            run(listOf("powershell", "-NoProfile", "-Command", command), root)
            probe.finish("s1", callId).forEach { change ->
                observer.captureBefore(change.path, change.before)
                observer.record(change.path, change.status, listOf(change.evidence))
            }
        }

        val entry = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = emptyList(),
            observed = observer.drain(),
            diffs = emptyList(),
            basePath = root.toString(),
        ).single()

        assertEquals("repeat.txt", entry.path)
        assertEquals(ChangeStatus.MODIFIED, entry.status)
        assertEquals(2, entry.evidence.mapNotNull { it.callId }.distinct().size)
        assertEquals(1, entry.additions)
        assertEquals(1, entry.deletions)
    }

    private fun runCommand(process: List<String>, commandText: String, target: Path, expected: ChangeStatus) {
        val probe = ToolPathProbe()
        val callId = "call-${System.nanoTime()}"
        val rawInput = buildJsonObject {
            put("cwd", root.toString())
            put("command", commandText)
        }
        probe.start(
            "s1",
            callId,
            "turn-1",
            rawInput,
            root.toString(),
        )
        run(process, root)
        val change = probe.finish("s1", callId).firstOrNull {
            turnEvidencePathKey(it.path) == turnEvidencePathKey(target.toString())
        }
        assertTrue(
            "No probed change for $target; command=$commandText; exists=${Files.exists(target)}; " +
                "hints=${toolPathHints(rawInput, root.toString())}",
            change != null,
        )
        assertEquals(expected, change?.status)
        assertEquals(ChangeEvidenceSource.PATH_PROBE, change?.evidence?.source)
    }

    private fun run(command: List<String>, directory: Path) {
        val process = ProcessBuilder(command)
            .directory(directory.toFile())
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertTrue("Timed out: $command", process.waitFor(20, TimeUnit.SECONDS))
        assertEquals("Command failed: $command\n$output", 0, process.exitValue())
    }

    private fun executable(name: String): Boolean = runCatching { run(listOf("where", name), root) }.isSuccess

    private fun windows(): Boolean = System.getProperty("os.name").orEmpty().contains("windows", ignoreCase = true)
}
