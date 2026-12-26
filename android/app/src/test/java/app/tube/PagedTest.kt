package app.tube

import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import uniffi.ffi.SearchPage
import uniffi.ffi.VideoItem

@OptIn(ExperimentalCoroutinesApi::class)
class PagedTest {
    private fun page(id: String, next: String?) =
        SearchPage(listOf(VideoItem(id, id, null, null, false)), next)

    @Test
    fun appendsPagesUntilThereIsNoContinuation() = runTest {
        val tokens = mutableListOf<String?>()
        val list = Paged(this, { fail(it.message) }) { token ->
            tokens += token
            if (token == null) page("a", "t1") else page("b", null)
        }

        list.refresh()
        advanceUntilIdle()
        list.more()
        advanceUntilIdle()
        list.more()
        advanceUntilIdle()

        assertEquals(listOf("a", "b"), list.videos.map { it.id })
        assertEquals(listOf(null, "t1"), tokens)
        assertFalse(list.loading)
    }

    @Test
    fun reportsAFailureAndStopsPaging() = runTest {
        var error: Exception? = null
        val list = Paged(this, { error = it }) { token ->
            if (token == null) page("a", "t1") else throw IOException("offline")
        }

        list.refresh()
        advanceUntilIdle()
        list.more()
        advanceUntilIdle()

        assertEquals("offline", error?.message)
        assertNull(list.next)
        assertEquals(1, list.videos.size)
        assertFalse(list.loading)
    }
}
