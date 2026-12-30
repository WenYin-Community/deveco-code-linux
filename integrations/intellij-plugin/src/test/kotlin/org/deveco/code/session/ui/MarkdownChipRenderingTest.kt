package org.deveco.code.session.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MarkdownChipRenderingTest {
    @Test
    fun `classifies local file references and keeps their click target`() {
        assertEquals("/tmp/Main.kt:42", localFileTarget("/tmp/Main.kt:42"))
        assertEquals("src/Main.ets", localFileTarget("src/Main.ets"))
        assertEquals(
            "D:%5Crepo%5Centry%5CMain.ets:42",
            localFileTarget("D:%5Crepo%5Centry%5CMain.ets:42"),
        )
    }

    @Test
    fun `classifies local file uris as local file chips but keeps web links out`() {
        assertNull(localFileTarget("https://example.com/a.html"))
        assertEquals("file:///C:/secret.txt", localFileTarget("file:///C:/secret.txt"))
        assertEquals("file:///C:/project/Main.ets#L10", localFileTarget("file:///C:/project/Main.ets#L10"))
        assertNull(localFileTarget("README"))
    }

    @Test
    fun `does not classify npm package specs as local file chips`() {
        assertNull(localFileTarget("@ohos/hypium@1.0.29"))
        assertNull(localFileTarget("@ohos/hamock@1.0.0"))
        assertNull(localFileTarget("@scope/package@^1.2.3"))
    }

    @Test
    fun `file link display names omit directories and line suffixes`() {
        assertEquals("Main.kt", localFileDisplayName("/Users/dev/src/Main.kt:42"))
        assertEquals("Main.ets", localFileDisplayName("D:%5Crepo%5Centry%5CMain.ets:42"))
        assertEquals("Guide.md", localFileDisplayName("docs/Guide.md#L7-L12"))
    }

    @Test
    fun `preview targets only include files the built-in browser can open`() {
        assertEquals("/tmp/report.html", previewFileTarget("/tmp/report.html"))
        assertEquals("/tmp/diagram.svg", previewFileTarget("/tmp/diagram.svg"))
        assertNull(previewFileTarget("/tmp/Main.kt"))
        assertNull(previewFileTarget("https://example.com/index.html"))
    }
}
