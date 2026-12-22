package com.infomaniak.euria.utils

import android.app.DownloadManager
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

    @Test
    fun `two paused retries leave room for manual downloads but other pauses still count`() {
        val retries = List(2) { DownloadManager.STATUS_PAUSED to DownloadManager.PAUSED_WAITING_TO_RETRY }
        val occupied = retries.count { (status, reason) -> queue.occupiesSlot(status, reason) }
        assertEquals(0, occupied)
        assertTrue(queue.canStart(occupied))
        assertTrue(queue.occupiesSlot(DownloadManager.STATUS_PAUSED, DownloadManager.PAUSED_WAITING_FOR_NETWORK))
        assertTrue(queue.occupiesSlot(DownloadManager.STATUS_PAUSED, DownloadManager.PAUSED_QUEUED_FOR_WIFI))
        assertTrue(queue.occupiesSlot(DownloadManager.STATUS_PENDING, 0))
        assertTrue(queue.occupiesSlot(DownloadManager.STATUS_RUNNING, 0))
        assertFalse(queue.occupiesSlot(DownloadManager.STATUS_FAILED, DownloadManager.ERROR_FILE_ERROR))
    }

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
