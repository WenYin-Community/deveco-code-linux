package org.deveco.code.session.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class ProfilerJumpLinkTest {

    @Test
    fun `accepts any suffix after the profiler prefix and keeps the whole url`() {
        val query = "deveco-studio://profiler?sessionID=sadsadsadsafd5454154&startTime=12121212"
        val path = "deveco-studio://profiler/sessions/sessionid?aaaD=1&startTime=2"
        val bare = "deveco-studio://profiler"

        assertEquals(query, ProfilerJumpLink.parse(query)?.url)
        assertEquals(path, ProfilerJumpLink.parse(path)?.url)
        assertEquals(bare, ProfilerJumpLink.parse(bare)?.url)
        assertEquals(
            "Profiler.NavigationRequest",
            ProfilerJumpLink.ACTION_ID,
        )
    }

    @Test
    fun `accepts a raw json query payload`() {
        val json =
            """{"type":"UNIT_RANGE_JUMP","params":{"sessionID":"sadsadsadsafd5454154",""" +
                """"startTime":"12121212","endTime":"213123151"}}"""
        val link = "deveco-studio://profiler?$json"

        assertEquals(link, ProfilerJumpLink.parse(link)?.url)
    }

    @Test
    fun `rejects other hosts schemes and encoded schemes`() {
        assertNull(ProfilerJumpLink.parse("deveco-studio://other?sessionID=1"))
        assertNull(ProfilerJumpLink.parse("deveco-studio://profilerx?sessionID=1"))
        assertNull(ProfilerJumpLink.parse("deveco-studio://Profiler.NavigationRequest?type=UNIT_RANGE_JUMP"))
        assertNull(ProfilerJumpLink.parse("https://profiler?sessionID=1"))
        assertNull(ProfilerJumpLink.parse("deveco-studio:/profiler"))
        assertNull(ProfilerJumpLink.parse("deveco-studio%3A%2F%2Fprofiler%3FsessionID%3D1"))
        assertNull(ProfilerJumpLink.parse(""))
    }
}
