package org.deveco.code.search

import org.junit.Assert.assertEquals
import org.junit.Test

class GlobalSearchDisplayTest {
    @Test
    fun recentRowsWithSameQueryHaveDistinctKeys() {
        val rows = listOf(
            SearchDisplayRow.Recent(RecentSearchEntry("deveco", "deveco", GlobalSearchKind.SESSION, 1L)),
            SearchDisplayRow.Recent(RecentSearchEntry("deveco", "deveco", GlobalSearchKind.ARTIFACT, 2L)),
        )

        assertEquals(rows.size, rows.map { it.key }.distinct().size)
    }
}
