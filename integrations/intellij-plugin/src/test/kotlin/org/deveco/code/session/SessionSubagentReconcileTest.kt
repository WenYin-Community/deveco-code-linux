package org.deveco.code.session

import org.deveco.code.acp.DevEcoHttpApi
import org.junit.Assert.assertEquals
import org.junit.Test

internal class SessionSubagentReconcileTest {

    private fun child(id: String, title: String) =
        DevEcoHttpApi.ChildSessionInfo(id = id, title = title, created = 0L, modelId = null, providerId = null)

    @Test
    fun `claimed children are excluded so same-named subagents do not share`() {
        // Two same-named parallel subagents: the first is already claimed by a
        // card whose metadata survived; the missing card must get the remaining
        // child, not the claimed one.
        val children = listOf(
            child("ses_a", "search things (@general subagent)"),
            child("ses_b", "search things (@general subagent)"),
        )
        val pools = reconcilePools(children, claimedIds = setOf("ses_a"))
        assertEquals(listOf("ses_b"), pools.getValue("search things").map { it.id })
    }

    @Test
    fun `names are normalized by stripping the subagent suffix`() {
        val pools = reconcilePools(listOf(child("ses_a", "deploy (@general subagent)")), emptySet())
        assertEquals(setOf("deploy"), pools.keys)
    }

    @Test
    fun `pools preserve stream order`() {
        val children = listOf(
            child("ses_1", "same (@general subagent)"),
            child("ses_2", "same (@general subagent)"),
            child("ses_3", "same (@general subagent)"),
        )
        assertEquals(
            listOf("ses_1", "ses_2", "ses_3"),
            reconcilePools(children, emptySet()).getValue("same").map { it.id },
        )
    }

    @Test
    fun `distinct names form separate pools`() {
        val children = listOf(
            child("ses_a", "alpha (@general subagent)"),
            child("ses_b", "beta (@general subagent)"),
        )
        val pools = reconcilePools(children, claimedIds = setOf("ses_a"))
        assertEquals(setOf("beta"), pools.keys)
    }
}
