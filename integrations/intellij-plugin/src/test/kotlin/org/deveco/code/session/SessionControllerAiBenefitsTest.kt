package org.deveco.code.session

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for the AI benefits URL behind the credit-exhausted card: the
 * official page is the default, a valid system property override wins (for
 * intranet test environments), and anything else falls back to the default.
 */
class SessionControllerAiBenefitsTest {

    private val official = "https://developer.huawei.com/consumer/cn/personalcenter/myAiBenefits/overview"

    @Test
    fun defaultsToOfficialBenefitsPage() {
        assertEquals(official, resolveAiBenefitsUrl(null))
        assertEquals(official, resolveAiBenefitsUrl(""))
        assertEquals(official, resolveAiBenefitsUrl("   "))
    }

    @Test
    fun validOverrideWins() {
        assertEquals("https://intranet.example/benefits", resolveAiBenefitsUrl("https://intranet.example/benefits"))
        assertEquals("http://127.0.0.1:18080/benefits", resolveAiBenefitsUrl("http://127.0.0.1:18080/benefits"))
        assertEquals("https://intranet.example/benefits", resolveAiBenefitsUrl("  https://intranet.example/benefits  "))
    }

    @Test
    fun invalidOverrideFallsBackToOfficialPage() {
        assertEquals(official, resolveAiBenefitsUrl("ftp://example/benefits"))
        assertEquals(official, resolveAiBenefitsUrl("not a url"))
        assertEquals(official, resolveAiBenefitsUrl("javascript:alert(1)"))
    }
}
