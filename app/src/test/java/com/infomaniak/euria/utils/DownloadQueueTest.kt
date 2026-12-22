package com.infomaniak.euria.utils

import com.infomaniak.euria.webview.DownloadCooldown
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadQueueTest {
    private val queue = DownloadQueue()

    @Test(timeout = 5000)
    fun `one preparing and four waiting exhaust capacity until cancellation`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val owner = launch {
            assertTrue(queue.submit(this) {
                started.complete(Unit)
                awaitCancellation()
            })
        }
        started.await()
        val release = CompletableDeferred<Unit>()
        repeat(4) { assertTrue(queue.submit(this) { release.await() }) }
        assertFalse(queue.submit(this) { error("Queue overflow") })
        owner.cancelAndJoin()
        assertTrue(queue.submit(this) {})
        release.complete(Unit)
        Unit
    }

    @Test(timeout = 5000)
    fun `same file can use both slots after cooldown even when first request is still preparing`() = runBlocking {
        val cooldown = DownloadCooldown()
        val url = "https://example.test/files/1/download"
        val release = CompletableDeferred<Unit>()
        val active = mutableListOf<String>()
        coroutineScope {
            fun click(now: Long) = cooldown.tryStart(url, now) && queue.submit(this) {
                release.await()
                if (queue.canStart(active.size)) active.add(url)
            }
            assertTrue(click(0))
            assertFalse(click(1499))
            assertTrue(click(1500))
            release.complete(Unit)
        }
        assertEquals(listOf(url, url), active)
        assertFalse(queue.canStart(active.size))
    }
}
