package com.infomaniak.euria.utils

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadQueueTest {
    private val queue = DownloadQueue()
    private fun file(id: Int) = DownloadKey(1, "https://example.test/files/$id/download".toHttpUrl())

    @Test(timeout = 5000)
    fun `one preparing and four waiting exhaust capacity until cancellation`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val owner = launch {
            assertTrue(queue.submit(this, file(1)) {
                started.complete(Unit)
                awaitCancellation()
            })
        }
        started.await()
        val release = CompletableDeferred<Unit>()
        assertFalse(queue.submit(this, file(1)) { error("Already preparing") })
        assertTrue(queue.submit(this, file(2)) { release.await() })
        assertFalse(queue.submit(this, file(2)) { error("Already waiting") })
        for (id in 3..5) assertTrue(queue.submit(this, file(id)) { release.await() })
        assertFalse(queue.submit(this, file(6)) { error("Queue overflow") })
        owner.cancelAndJoin()
        assertTrue(queue.submit(this, file(1)) {})
        release.complete(Unit)
        Unit
    }

    @Test
    fun `active URLs block duplicates across accounts and allow retry after completion`() {
        val active = listOf(file(1).url.toString())
        assertFalse(queue.canStart(file(1).copy(userId = 2).url, active))
        assertTrue(queue.canStart(file(2).url, active))
        assertFalse(queue.canStart(file(3).url, active + file(2).url.toString()))
        assertTrue(queue.canStart(file(1).url, emptyList()))
    }
}
