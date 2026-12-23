
// Compact table-driven assertions keep this file within the test raw-line gate.
@file:Suppress("ktlint")

package org.deveco.code.session.ui.selection

import org.deveco.code.session.model.conversation.AssistantContentState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionIntervalTest {
    @Test
    fun `document interval selects hidden lines in document order without visibility authority`() {
        val document = doc(block("before", "before", messageId = "m"), rowBlock("command", "cmd0\ncmd1", messageId = "m"), rowBlock("output", "out0\nout1", messageId = "m"), block("after", "after", messageId = "m"))
        val range = document.range("before", 0, "output", 4)
        val contributions = resolve(document, range)
        assertEquals(listOf("before", "command", "output"), contributions.keys.toList())
        assertEquals(listOf(listOf(0..6), listOf(0..9), listOf(0..4)), contributions.values.toList())
        assertEquals("before\n\ncmd0\ncmd1\n\nout0", document.serializeSelection(range, contributions))
        assertEquals(contributions, resolve(document, document.range("output", 4, "before", 0)))
        val onlyAfter = resolve(document, document.range("after", 0, "after", 3))
        assertEquals(listOf("after"), onlyAfter.keys.toList())
        assertEquals(listOf(listOf(0..3)), onlyAfter.values.toList())
    }
    @Test
    fun `row policy selects whole hidden rows blank rows crlf trailing newline reverse and multi member`() {
        val row = doc(rowBlock("r", "a\nbb\ncc", messageId = "m"))
        val range = row.range("r", 1, "r", 4)
        val partial = resolve(row, range)
        assertEquals(listOf(listOf(0..4)), partial.values.toList())
        assertEquals("a\nbb", row.serializeSelection(range, partial))
        assertEquals(partial, resolve(row, row.range("r", 4, "r", 1)))
        val trailing = doc(rowBlock("t", "dd\n", messageId = "m"))
        val trailingRange = trailing.range("t", 0, "t", 3)
        assertEquals("dd", trailing.serializeSelection(trailingRange, resolve(trailing, trailingRange)))
        val crlf = doc(rowBlock("c", "aa\r\nbb\r\n", messageId = "m"))
        val crlfRange = crlf.range("c", 0, "c", 8)
        val crlfContributions = resolve(crlf, crlfRange)
        assertEquals(listOf(listOf(0..6)), crlfContributions.values.toList())
        assertEquals("aa\nbb", crlf.serializeSelection(crlfRange, crlfContributions))
        val blankDoc = doc(rowBlock("blank", "\n", messageId = "m"))
        val blankRange = blankDoc.range("blank", 0, "blank", 1)
        val blank = resolve(blankDoc, blankRange)
        assertEquals(listOf(blank.keys.toList(), blank["blank"]), listOf(listOf("blank"), emptyList<IntRange>()))
        assertEquals("", blankDoc.serializeSelection(blankRange, blank))
        val spaced = doc(block("before", "x"), rowBlock("blank", "\n"), block("after", "y"))
        val spacedRange = spaced.range("before", 0, "after", 1)
        val spacedContributions = resolve(spaced, spacedRange)
        assertEquals(listOf("before", "blank", "after"), spacedContributions.keys.toList())
        assertEquals(listOf(listOf(0..1), emptyList<IntRange>(), listOf(0..1)), spacedContributions.values.toList())
        assertEquals("x\n\ny", spaced.serializeSelection(spacedRange, spacedContributions))
        val rows = listOf(rowBlock("f0", "src/a.kt"), rowBlock("f1", "src/b.kt", join = SelectionJoin.NEWLINE), rowBlock("f2", "src/c.kt", join = SelectionJoin.NEWLINE))
        val rowsDoc = doc(*rows.toTypedArray())
        val rowsRange = rowsDoc.range("f1", 2, "f2", 4)
        val rowsContributions = resolve(rowsDoc, rowsRange)
        assertEquals(listOf("f1", "f2"), rowsContributions.keys.toList())
        assertEquals(listOf(listOf(0..8), listOf(0..8)), rowsContributions.values.toList())
        assertEquals("src/b.kt\nsrc/c.kt", rowsDoc.serializeSelection(rowsRange, rowsContributions))
        val rowsReverse = rowsDoc.range("f2", 4, "f1", 2)
        assertEquals("src/b.kt\nsrc/c.kt", rowsDoc.serializeSelection(rowsReverse, resolve(rowsDoc, rowsReverse)))
    }
    @Test
    fun `code directional policy preserves over bound multi block boundaries empty entries and caps`() {
        val c1Text = (1..6).joinToString("\n") { "c1-$it" }
        val c2Text = (1..3).joinToString("\n") { "c2-$it" }
        val c3Text = "c3-1\nc3-2"
        val document = doc(block("before", "intro"), block("c1", c1Text, kind = SelectionBlockKind.CODE), block("mid", "middle"), block("c2", c2Text, kind = SelectionBlockKind.CODE), block("c3", c3Text, kind = SelectionBlockKind.CODE), block("after", "outro"))
        val anchor = CodeTextIndex(c1Text).offset(2, 2)
        val focus = CodeTextIndex(c2Text).offset(1, 2)
        val insideRange = document.range("c1", anchor, "c2", focus)
        val inside = resolve(document, insideRange)
        assertEquals(listOf("c1", "mid", "c2"), inside.keys.toList())
        assertEquals(listOf(listOf(anchor..c1Text.length), listOf(0..6), listOf(0..focus)), inside.values.toList())
        assertEquals(inside, resolve(document, document.range("c2", focus, "c1", anchor)))
        val allRange = document.range("before", 0, "after", 2)
        val all = resolve(document, allRange)
        assertEquals(listOf("before", "c1", "mid", "c2", "c3", "after"), all.keys.toList())
        assertEquals(listOf(listOf(0..c1Text.length), listOf(0..c2Text.length), listOf(0..c3Text.length)), listOf(all["c1"], all["c2"], all["c3"]))
        val copy = document.serializeSelection(allRange, all)
        assertTrue(copy.startsWith("intro\n\nc1-1") && copy.contains(c3Text) && copy.endsWith("$c3Text\n\nou"))
        val boundary = resolve(document, document.range("c1", c1Text.length, "c2", focus))
        assertEquals(listOf("c1", "mid", "c2"), boundary.keys.toList())
        assertEquals(listOf(emptyList<IntRange>(), listOf(0..6), listOf(0..focus)), boundary.values.toList())
        val same = resolve(document, document.range("c1", anchor, "c1", anchor))
        assertEquals(listOf("c1"), same.keys.toList())
        assertEquals(listOf(emptyList<IntRange>()), same.values.toList())
        val unrelated = resolve(document, document.range("before", 0, "before", 2))
        assertFalse(unrelated.keys.any { it.startsWith("c") })
        val resolver = SelectionIntervalResolver()
        val oldDoc = codeDoc(c1Text)
        assertEquals(listOf(0..c1Text.length), resolver.resolve(oldDoc, oldDoc.outerRange(), true)["c1"])
        val grown = "$c1Text\nc1-7"
        val grownDoc = codeDoc(grown)
        val grownRange = grownDoc.outerRange()
        assertEquals(listOf(0..c1Text.length), resolver.resolve(grownDoc, grownRange, false)["c1"])
        assertEquals(listOf(0..grown.length), resolver.resolve(grownDoc, grownRange, true)["c1"])
        val replacedDoc = codeDoc("other")
        assertEquals(listOf(0..5), resolver.resolve(replacedDoc, replacedDoc.outerRange(), false)["c1"])
        val shrunkDoc = codeDoc("ot")
        assertEquals(listOf(0..2), resolver.resolve(shrunkDoc, shrunkDoc.outerRange(), false)["c1"])
        assertTrue(resolver.resolve(shrunkDoc, null, false).isEmpty())
        val clearedDoc = codeDoc("ot\nappended")
        assertEquals(listOf(0..11), resolver.resolve(clearedDoc, clearedDoc.outerRange(), false)["c1"])
        val emptyResolver = SelectionIntervalResolver()
        val emptyDoc = codeDoc("", "empty")
        val emptyRange = emptyDoc.outerRange()
        assertEquals(listOf(emptyList<IntRange>()), listOf(emptyResolver.resolve(emptyDoc, emptyRange, true)["empty"]))
        val grownEmpty = codeDoc("ab", "empty")
        assertEquals(emptyList<IntRange>(), emptyResolver.resolve(grownEmpty, emptyRange, false)["empty"])
        assertEquals(listOf(0..2), emptyResolver.resolve(grownEmpty, emptyRange, true)["empty"])
        val pruneResolver = SelectionIntervalResolver()
        val pruneOld = pruneDoc("aa\nbb", "cc\ndd")
        pruneResolver.resolve(pruneOld, pruneOld.range("before", 0, "after", 5), true)
        val pruneNew = pruneDoc("aa\nbb\nX", "cc\ndd\nY")
        val subset = pruneResolver.resolve(pruneNew, pruneNew.range("p2", 0, "after", 5), false)
        assertEquals(listOf("p2", "after"), subset.keys.toList())
        assertEquals(listOf(0..5), subset["p2"])
        val pruneAll = pruneResolver.resolve(pruneNew, pruneNew.range("before", 0, "after", 5), false)
        assertEquals(listOf(listOf(0..7), listOf(0..5)), listOf(pruneAll["p1"], pruneAll["p2"]))
    }
    @Test
    fun `character policy preserves atom table snapping markdown copy and empty table cells`() {
        val golden = documentOf(agentItem("a1", goldenMarkdown()))
        val first = golden.blocks.first()
        val last = golden.blocks.last()
        val goldenRange = golden.range(first.key, 0, last.key, last.text.length)
        val contributions = resolve(golden, goldenRange)
        val fallback = golden.serializeSelection(goldenRange)
        assertEquals(fallback, golden.serializeSelection(goldenRange, contributions))
        assertEquals(golden.blocks.map { it.key }, contributions.keys.toList())
        val emptyCell = golden.blocks.first { it.tableCell != null && it.text.isEmpty() }
        assertEquals(listOf(0..0), contributions[emptyCell.key])
        val empty = golden.selectedFragments(goldenRange, contributions).filter { it.block.key == emptyCell.key }
        assertEquals(listOf(emptyCell to (0 to 0)), empty.map { it.block to (it.start to it.end) })
        val forcedMap = contributions + (emptyCell.key to emptyList())
        val forced = golden.selectedFragments(goldenRange, forcedMap).filter { it.block.key == emptyCell.key }
        assertEquals(listOf(emptyCell to (0 to 0)), forced.map { it.block to (it.start to it.end) })
        assertTrue(fallback.contains("A\t\n1\t"))
        val paragraph = golden.blocks.first { it.text.contains("Para ") }
        val partialRange = golden.range(paragraph.key, 5, paragraph.key, 12)
        val partial = resolve(golden, partialRange)
        assertEquals(listOf(paragraph.key), partial.keys.toList())
        assertEquals(golden.serializeSelection(partialRange), golden.serializeSelection(partialRange, partial))
        val plain = block("plain", "hello world", messageId = "m")
        val plainDoc = doc(plain)
        val plainRange = plainDoc.range("plain", 2, "plain", 5)
        assertEquals(listOf(listOf(2..5)), resolve(plainDoc, plainRange).values.toList())
        assertEquals(listOf(2..5), plainSelectionRanges(plain, 2, 5))
        assertEquals("llo", plainDoc.serializeSelection(plainRange, resolve(plainDoc, plainRange)))
        val inline = documentOf(agentItem("a1", "see [Main.kt](/repo/src/Main.kt) end")).block("a1:md:0")!!
        val atom = inline.textMap.atoms.single()
        val inlineDoc = doc(inline)
        val atomStart = atom.copyStart + 1
        val atomRange = inlineDoc.range("a1:md:0", atomStart, "a1:md:0", atomStart + 1)
        val atomContributions = resolve(inlineDoc, atomRange)
        assertEquals(listOf(atom.copyStart..atom.copyEnd), atomContributions["a1:md:0"])
        assertEquals("Main.kt", inlineDoc.serializeSelection(atomRange, atomContributions))
        val imageDoc = documentOf(agentItem("a1", "![alt](/repo/pic.png)"), options = SelectionBuildOptions(imageText = { _, _ -> "IMG" }))
        val imageRange = imageDoc.range("a1:md:0", 0, "a1:md:0", 0)
        val imageContributions = resolve(imageDoc, imageRange)
        assertEquals(listOf(listOf(0..3)), imageContributions.values.toList())
        assertEquals("IMG", imageDoc.serializeSelection(imageRange, imageContributions))
        val crossDoc = doc(block("a", "Hello\r\nworld\r!", messageId = "m1"), block("b", "Tail", messageId = "m2"))
        val crossRange = crossDoc.range("a", 2, "b", 2)
        val cross = resolve(crossDoc, crossRange)
        assertEquals(listOf("a", "b"), cross.keys.toList())
        assertEquals("llo\nworld\n!\n\nTa", crossDoc.serializeSelection(crossRange, cross))
        assertEquals(crossDoc.serializeSelection(crossRange), crossDoc.serializeSelection(crossRange, cross))
    }
    @Test
    fun `interaction cap applies to character row code streaming markdown and tool output transitions`() {
        val charText = "char0\nchar1"
        val rowText = "row0\nrow1"
        val codeText = "code0\ncode1"
        fun blocks(char: String = charText, row: String = rowText, code: String = codeText) = listOf(
            block("before", "head", messageId = "m"), block("char", char, messageId = "m"), rowBlock("row", row, messageId = "m"),
            block("code", code, kind = SelectionBlockKind.CODE, messageId = "m"), block("after", "tail", messageId = "m"),
        )
        val document = doc(*blocks().toTypedArray())
        val range = document.range("before", 0, "after", 4)
        val resolver = SelectionIntervalResolver()
        val initial = resolver.resolve(document, range, true)
        val initialExpected = listOf(listOf(0..4), listOf(0..11), listOf(0..9), listOf(0..11), listOf(0..4))
        assertEquals(initialExpected, initial.values.toList())
        val appended = doc(*blocks("$charText\nchar2", "$rowText\nrow2", "$codeText\ncode2").toTypedArray())
        val appendedRange = appended.range("before", 0, "after", 4)
        val capped = resolver.resolve(appended, appendedRange, false)
        assertEquals(initialExpected, capped.values.toList())
        val cappedCopy = appended.serializeSelection(appendedRange, capped)
        assertFalse(listOf("char2", "row2", "code2").any { cappedCopy.contains(it) })
        val interacted = resolver.resolve(appended, appendedRange, true)
        assertEquals(listOf(listOf(0..17), listOf(0..14), listOf(0..17)), listOf(interacted["char"], interacted["row"], interacted["code"]))
        val interactedCopy = appended.serializeSelection(appendedRange, interacted)
        assertTrue(listOf("char2", "row2", "code2").all { interactedCopy.contains(it) })
        val oldMarkdown = documentOf(agentItem("a1", "hello world", AssistantContentState.Streaming))
        val newMarkdown = documentOf(agentItem("a1", "hello world more", AssistantContentState.Streaming))
        val markdownRange = oldMarkdown.range("a1:md:0", 0, "a1:md:0", 5)
        val reconciled = reconcileSelection(SelectionSnapshot(oldMarkdown, markdownRange), newMarkdown)!!
        val markdownResolver = SelectionIntervalResolver()
        assertEquals(listOf(0..5), markdownResolver.resolve(oldMarkdown, markdownRange, true)["a1:md:0"])
        assertEquals(listOf(0..5), markdownResolver.resolve(newMarkdown, reconciled, false)["a1:md:0"])
        assertEquals(listOf(0..5), markdownResolver.resolve(newMarkdown, reconciled, true)["a1:md:0"])
        val toolOld = toolDoc(rowBlock(toolOutputKey("bash"), "out0\nout1", messageId = "t"))
        val toolRange = toolOld.range("before", 0, "after", 4)
        val toolNew = toolDoc(rowBlock(toolOutputKey("bash"), "out0\nout1\nout2", messageId = "t"))
        val toolResolver = SelectionIntervalResolver()
        assertEquals(listOf(0..9), toolResolver.resolve(toolOld, toolRange, true)[toolOutputKey("bash")])
        assertEquals(listOf(0..9), toolResolver.resolve(toolNew, toolRange, false)[toolOutputKey("bash")])
        assertEquals(listOf(0..14), toolResolver.resolve(toolNew, toolRange, true)[toolOutputKey("bash")])
        val charOld = toolDoc(block(toolOutputKey("web"), "pre\nvisible", messageId = "t"))
        val charRange = charOld.range("before", 0, "after", 4)
        val charNew = toolDoc(block(toolOutputKey("web"), "pre\nvisible-more", messageId = "t"))
        val charResolver = SelectionIntervalResolver()
        assertEquals(listOf(0..11), charResolver.resolve(charOld, charRange, true)[toolOutputKey("web")])
        assertEquals(listOf(0..11), charResolver.resolve(charNew, charRange, false)[toolOutputKey("web")])
        assertEquals(listOf(0..16), charResolver.resolve(charNew, charRange, true)[toolOutputKey("web")])
        val singleOld = doc(block("single", "hello", messageId = "m"))
        val singleRange = singleOld.range("single", 0, "single", 5)
        val singleNew = doc(block("single", "hello world", messageId = "m"))
        val reconciledSingle = reconcileSelection(SelectionSnapshot(singleOld, singleRange), singleNew)!!
        val singleResolver = SelectionIntervalResolver()
        assertEquals(listOf(0..5), singleResolver.resolve(singleNew, reconciledSingle, false)["single"])
        val interactedSingle = singleResolver.resolve(singleNew, reconciledSingle, true)
        assertEquals(listOf(0..5), interactedSingle["single"])
        assertEquals("hello", singleNew.serializeSelection(reconciledSingle, interactedSingle))
        val pipeline = SelectionPipeline(
            object : SelectionPipelineAccess {
                override val document: SelectionDocument = document
                override val dragAnchor: SelectionEndpoint? = null
                override fun geometry(): GeometrySnapshot = error("unused")
                override fun index(block: SelectionBlock): CodeTextIndex = error("unused")
                override fun snap(blockKey: String, text: String, offset: Int, biasAfter: Boolean): Int = error("unused")
            },
            SelectionIntervalResolver(),
            { SelectionHitTest { _, _, _, _ -> error("unused") } },
        )
        assertTrue(pipeline.refresh(range))
        assertFalse(pipeline.refresh(range))
        assertEquals(initialExpected, pipeline.currentContributions.values.toList())
        assertTrue(pipeline.refresh(null))
        assertTrue(pipeline.currentContributions.isEmpty())
    }
    @Test
    fun `code text index memo and grapheme snap helpers remain exact`() {
        val index = CodeTextIndex("ab\n\ncd")
        assertEquals(
            listOf(3, 0, 3, 4, 2, 3, 6, 2, 6, 0, 3, 0, 1, 2, 2, 0),
            listOf(index.lineCount, index.lineStart(0), index.lineStart(1), index.lineStart(2), index.lineEnd(0), index.lineEnd(1), index.lineEnd(2), index.offset(0, 99), index.offset(99, 2), index.offset(-1, -5), index.offset(1, 0), index.lineOf(0), index.lineOf(3), index.lineOf(5), index.columnOf(99), index.lineOf(-5)),
        )
        val trailing = CodeTextIndex("a\n")
        assertEquals(listOf(2, 2, 1, 1, 2), listOf(trailing.lineCount, trailing.lineStart(1), trailing.lineOf(2), trailing.rowEnd(0), trailing.rowEnd(1)))
        val crlf = CodeTextIndex("a\r\nb")
        assertEquals(listOf(1, 4, 1, 1), listOf(crlf.rowEnd(0), crlf.rowEnd(1), crlf.lineOf(3), crlf.columnOf(4)))
        val memo = CodeTextMemo()
        val text = "line1\nline2"
        val first = memo.index("k", text)
        assertSame(first, memo.index("k", text))
        val second = memo.index("k", "$text\nline3")
        assertNotSame(first, second)
        assertEquals(3, second.lineCount)
        val copy = String(text.toCharArray())
        val copyIndex = memo.index("k", copy)
        assertNotSame(second, copyIndex)
        memo.retain { it == "k" }
        assertSame(copyIndex, memo.index("k", copy))
        memo.retain { it == "other" }
        assertNotSame(copyIndex, memo.index("k", copy))
        assertEquals(listOf(3, 1), listOf(memo.snap("k", "a\uD83D\uDE00b\nc", 2, true), memo.snap("k", "a\uD83D\uDE00b", 2, false)))
        val beforeClear = memo.index("k", copy)
        memo.clear()
        assertNotSame(beforeClear, memo.index("k", copy))
        assertEquals(listOf(0..4, 6..7, 8..9), mergeRanges(listOf(0..2, 2..4, 6..7, 8..9)))
        assertEquals(listOf(0..7, 10..12), mergeRanges(listOf(0..5, 3..7, 10..10, 10..12)))
        assertEquals(emptyList<IntRange>(), mergeRanges(emptyList()))
    }
    @Test
    fun `hidden multi member bash file and edit viewports copy command rows and output prefixes`() {
        val commandText = "echo hidden"
        val command = block(toolCommandKey("bash"), commandText, join = SelectionJoin.NEWLINE, textMap = bashCommandTextMap(commandText.length), granularity = SelectionGranularity.ROW)
        val output = rowBlock(toolOutputKey("bash"), "out0\nout1\nout2", join = SelectionJoin.NEWLINE)
        val bashDoc = doc(command, output)
        val bashRange = bashDoc.range(command.key, 5, output.key, 8)
        val bashContributions = resolve(bashDoc, bashRange)
        assertEquals(listOf("bash:tool:command", "bash:tool:output"), bashContributions.keys.toList())
        assertEquals(listOf(listOf(0..commandText.length), listOf(0..9)), bashContributions.values.toList())
        assertEquals("echo hidden\nout0\nout1", bashDoc.serializeSelection(bashRange, bashContributions))
        val bashReverse = bashDoc.range(output.key, 8, command.key, 5)
        assertEquals("echo hidden\nout0\nout1", bashDoc.serializeSelection(bashReverse, resolve(bashDoc, bashReverse)))
        val outputOnly = bashDoc.range(output.key, 1, output.key, 8)
        val outputContributions = resolve(bashDoc, outputOnly)
        assertEquals(listOf(output.key), outputContributions.keys.toList())
        assertEquals("out0\nout1", bashDoc.serializeSelection(outputOnly, outputContributions))
        val paths = listOf("src/a.kt", "src/b.kt", "src/c.kt", "src/d.kt")
        fun fileRows(prefix: String) = paths.mapIndexed { index, path -> rowBlock(toolFileKey(prefix, index), path, messageId = prefix, join = if (index == 0) SelectionJoin.BLOCK else SelectionJoin.NEWLINE) }
        fun fileCopy(prefix: String): String {
            val rows = fileRows(prefix)
            val fileDoc = doc(*rows.toTypedArray())
            val range = fileDoc.range(rows[1].key, 2, rows[2].key, 4)
            val contributions = resolve(fileDoc, range)
            assertEquals(listOf(rows[1].key, rows[2].key), contributions.keys.toList())
            return fileDoc.serializeSelection(range, contributions)
        }
        assertEquals("src/b.kt\nsrc/c.kt", fileCopy("glob"))
        assertEquals("src/b.kt\nsrc/c.kt", fileCopy("edit"))
        val child = block(childPathKey("t1"), "src/Main.kt", messageId = "t1", join = SelectionJoin.NEWLINE, granularity = SelectionGranularity.ROW)
        val childDoc = doc(block("user", "ask", messageId = "u"), child)
        assertEquals(listOf(listOf(0..3), listOf(0..11)), resolve(childDoc, childDoc.range("user", 0, child.key, 5)).values.toList())
        val answer = "hidden0\nhidden1\nvisible2"
        listOf("glob", "grep").forEach { name ->
            val rowDoc = doc(block("ask", "q", messageId = "u"), rowBlock(toolOutputKey(name), answer, messageId = "t"))
            val range = rowDoc.range("ask", 0, toolOutputKey(name), 19)
            val contributions = resolve(rowDoc, range)
            assertEquals(listOf(0..24), contributions[toolOutputKey(name)])
            assertEquals("q\n\nhidden0\nhidden1\nvisible2", rowDoc.serializeSelection(range, contributions))
        }
        listOf("webfetch", "generic", "question", "subagent", "switch_cwd").forEach { name ->
            val charDoc = doc(block("ask", "q", messageId = "u"), block(toolOutputKey(name), answer, messageId = "t"))
            val range = charDoc.range("ask", 0, toolOutputKey(name), 19)
            val contributions = resolve(charDoc, range)
            assertEquals(listOf(0..19), contributions[toolOutputKey(name)])
            assertEquals("q\n\nhidden0\nhidden1\nvis", charDoc.serializeSelection(range, contributions))
        }
    }
    @Test
    fun `highlight ranges clip to real visible lines columns and hidden content never paints`() {
        val text = "hidden0\nvisible1\nvisible2\ntail3"
        val index = CodeTextIndex(text)
        val lineRanges = listOf(index.lineStart(1)..index.lineEnd(1), index.lineStart(2)..index.lineEnd(2))
        assertEquals(lineRanges, clipRangesToViewport(listOf(0..text.length), index, CodeViewport(1, 2)))
        val columns = CodeViewport(1, 2, mapOf(1 to 2..5))
        val columnRanges = listOf(index.lineStart(1) + 2..index.lineStart(1) + 6, index.lineStart(2)..index.lineEnd(2))
        assertEquals(columnRanges, clipRangesToViewport(listOf(0..text.length), index, columns))
        assertTrue(clipRangesToViewport(listOf(0..text.length), index, CodeViewport(0, -1)).isEmpty())
        assertTrue(clipRangesToViewport(listOf(1..1), index, CodeViewport(1, 2)).isEmpty())
        val blank = CodeTextIndex("a\n\nb")
        assertTrue(clipRangesToViewport(listOf(0..4), blank, CodeViewport(1, 1)).isEmpty())
        assertEquals(listOf(2..2), clipRangesToViewport(listOf(2..2), blank, CodeViewport(1, 1)))
        assertEquals(listOf(1..1), clipRangesToViewport(listOf(1..1), CodeTextIndex("ab\ncd"), CodeViewport(0, 0)))
        val rig = GeometryRig()
        val lineText = "l0\nl1\nl2\nl3"
        val visibleBlock = block("code", lineText, kind = SelectionBlockKind.CODE)
        val hiddenBlock = block("hidden", lineText, kind = SelectionBlockKind.CODE)
        val container = rig.container("tool", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(0f, 0f, 400f, 480f), viewportKey = "tool")
        fun build(key: String, rect: SelectionRect): GeometrySnapshot {
            val selected = if (key == "code") visibleBlock else hiddenBlock
            return rig.snapshot(SelectionDocument(listOf(selected)), listOf(rig.block(selected, rect, viewportKey = "tool")), listOf(container))
        }
        val visibleSnapshot = build("code", SelectionRect(0f, 460f, 400f, 540f))
        val hiddenSnapshot = build("hidden", SelectionRect(0f, 490f, 400f, 570f))
        val visibleMember = visibleSnapshot.container("tool")!!.members.single()
        val hiddenMember = hiddenSnapshot.container("tool")!!.members.single()
        assertEquals(listOf(true, CodeViewport(0, 0)), listOf(visibleMember.visible, visibleMember.viewport))
        assertEquals(listOf(false, CodeViewport(0, -1)), listOf(hiddenMember.visible, hiddenMember.viewport))
        val visibleIndex = CodeTextIndex(lineText)
        assertEquals(listOf(0..2), clipRangesToViewport(listOf(0..lineText.length), visibleIndex, visibleMember.viewport))
        assertTrue(clipRangesToViewport(listOf(0..lineText.length), visibleIndex, hiddenMember.viewport).isEmpty())
        assertEquals(BlockHighlight(SelectionRect(0f, 0f, 400f, 20f), listOf(HighlightSpan(0, 2, false))), blockHighlight(visibleSnapshot, "code", listOf(0..lineText.length), lineText.length))
        assertNull(blockHighlight(hiddenSnapshot, "hidden", listOf(0..lineText.length), lineText.length))
    }
    @Test
    fun `row trailing newline streaming keeps appended rows unselected for middle and focus blocks`() {
        val old = doc(block("before", "head", messageId = "m"), rowBlock("mid", "row0\n", messageId = "m"), rowBlock("focus", "row0\n", messageId = "m"), block("after", "tail", messageId = "m"))
        val grown = doc(block("before", "head", messageId = "m"), rowBlock("mid", "row0\nrow1", messageId = "m"), rowBlock("focus", "row0\nrow1", messageId = "m"), block("after", "tail", messageId = "m"))
        val midRange = old.range("before", 0, "after", 4)
        val focusRange = old.range("before", 0, "focus", 5)
        val midResolver = SelectionIntervalResolver()
        val focusResolver = SelectionIntervalResolver()
        assertEquals(listOf(listOf(0..4), listOf(0..4)), listOf(midResolver.resolve(old, midRange, true)["mid"], focusResolver.resolve(old, focusRange, true)["focus"]))
        val midReconciled = reconcileSelection(SelectionSnapshot(old, midRange), grown)!!
        val focusReconciled = reconcileSelection(SelectionSnapshot(old, focusRange), grown)!!
        val cappedMid = midResolver.resolve(grown, midReconciled, false)
        val cappedFocus = focusResolver.resolve(grown, focusReconciled, false)
        assertEquals(listOf(listOf(0..4), listOf(0..4)), listOf(cappedMid["mid"], cappedFocus["focus"]))
        val cappedMidCopy = grown.serializeSelection(midReconciled, cappedMid)
        val cappedFocusCopy = grown.serializeSelection(focusReconciled, cappedFocus)
        assertFalse(cappedMidCopy.contains("row1") || cappedFocusCopy.contains("row1"))
        assertTrue(cappedMidCopy.contains("row0") && cappedFocusCopy.contains("row0"))
        val interactedMid = midResolver.resolve(grown, midReconciled, true)
        val extendedFocusRange = grown.range("before", 0, "focus", 9)
        val interactedFocus = focusResolver.resolve(grown, extendedFocusRange, true)
        assertEquals(listOf(listOf(0..9), listOf(0..9)), listOf(interactedMid["mid"], interactedFocus["focus"]))
        assertTrue(grown.serializeSelection(midReconciled, interactedMid).contains("row0\nrow1") && grown.serializeSelection(extendedFocusRange, interactedFocus).contains("row0\nrow1"))
        assertEquals(listOf(0..2, 3..5, 0..4, 0..9), listOf(rowExpandedRange("aa\n", 0, 3), rowExpandedRange("aa\nbb\ncc", 4, 5), rowExpandedRange("row0\nrow1", 0, 5), rowExpandedRange("row0\nrow1", 0, 9)))
    }
    private fun doc(vararg blocks: SelectionBlock) = SelectionDocument(blocks.toList())
    private fun resolve(document: SelectionDocument, range: SelectionRange?, interaction: Boolean = true): Map<String, List<IntRange>> = SelectionIntervalResolver().resolve(document, range, interaction)
    private fun SelectionDocument.range(fromKey: String, fromOffset: Int, toKey: String, toOffset: Int) = normalizeRange(endpoint(fromKey, fromOffset), endpoint(toKey, toOffset))!!
    private fun SelectionDocument.outerRange() = range("before", 0, "after", 5)
    private fun codeDoc(text: String, key: String = "c1") = SelectionDocument(listOf(block("before", "intro"), block(key, text, kind = SelectionBlockKind.CODE), block("after", "outro")))
    private fun pruneDoc(p1: String, p2: String) = SelectionDocument(listOf(block("before", "intro"), block("p1", p1, kind = SelectionBlockKind.CODE), block("p2", p2, kind = SelectionBlockKind.CODE), block("after", "outro")))
    private fun toolDoc(center: SelectionBlock) = SelectionDocument(listOf(block("before", "head", messageId = "u"), center, block("after", "tail", messageId = "u")))
}
