package org.deveco.code.acp

import org.junit.Assert.assertEquals
import org.junit.Test

class SessionPathTest {
    @Test
    fun `encodes session identity and project directory for rename requests`() {
        assertEquals(
            "session/ses%20a%2Fb?directory=C%3A%5Cwork%5Cproject+one%26two",
            DevEcoHttpApi.sessionPath("ses a/b", "C:\\work\\project one&two"),
        )
    }
}
