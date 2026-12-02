package org.deveco.code.session

import org.deveco.code.session.model.SessionViewState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Unit tests for [SessionViewStateStore]: per-session view-state storage with
 * atomic read-modify-write updates.
 */
class SessionViewStateStoreTest {

    private fun state(anchor: String? = null): SessionViewState = SessionViewState(
        anchorMessageId = anchor,
        firstVisibleItemIndex = 0,
        firstVisibleItemOffset = 0,
        followTail = true,
        expandedThoughts = emptyMap(),
        expandedTools = emptyMap(),
        previewFilePath = null,
        previewLine = null,
        previewOffset = null,
        previewLimit = null,
        previewProportion = 0f,
    )

    @Test
    fun getReturnsNullForUnknownSession() {
        assertNull(SessionViewStateStore().get("missing"))
    }

    @Test
    fun saveStoresStatePerSession() {
        val store = SessionViewStateStore()
        val a = state("a")
        val b = state("b")
        store.save("s1", a)
        store.save("s2", b)
        assertSame(a, store.get("s1"))
        assertSame(b, store.get("s2"))
    }

    @Test
    fun updateTransformsExistingStateAtomically() {
        val store = SessionViewStateStore()
        store.save("s1", state("old"))
        store.update("s1") { existing -> existing!!.copy(anchorMessageId = "new") }
        assertEquals("new", store.get("s1")?.anchorMessageId)
    }

    @Test
    fun updateCreatesStateWhenAbsent() {
        val store = SessionViewStateStore()
        store.update("s1") { existing ->
            assertNull(existing)
            state("from null")
        }
        assertEquals("from null", store.get("s1")?.anchorMessageId)
    }

    @Test
    fun updateReturningNullRemovesEntry() {
        val store = SessionViewStateStore()
        store.save("s1", state("doomed"))
        store.update("s1") { null }
        assertNull(store.get("s1"))
    }

    @Test
    fun removeClearsState() {
        val store = SessionViewStateStore()
        store.save("s1", state("anchor"))
        store.remove("s1")
        assertNull(store.get("s1"))
    }
}
