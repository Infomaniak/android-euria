package com.infomaniak.euria.utils

import com.infomaniak.core.login.ApiToken
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountDownloadTest {
    private var activeId = 1
    private val tokens = mutableMapOf(1 to token(1, "original"), 2 to token(2, "other"))
    private val queued = mutableListOf<Pair<Int, String>>()

    private fun token(id: Int, value: String) = ApiToken(accessToken = value, tokenType = "Bearer", userId = id)

    @Test
    fun `missing or empty access tokens stop before HEAD`() = runBlocking {
        for (credential in listOf(null, token(1, ""), token(1, " "))) {
            assertFalse(enqueueAccountDownload<Unit>(
                userId = 1,
                currentUserId = { activeId },
                tokenFor = { credential },
                prepare = { error("Unexpected HEAD") },
                enqueue = { _, _ -> error("Unexpected download") },
            ))
        }
    }

    @Test
    fun `cancellation during preparation prevents enqueue even without another suspension`() = runBlocking {
        val job = launch {
            enqueueAccountDownload(
                userId = activeId,
                currentUserId = { activeId },
                tokenFor = { tokens[it] },
                prepare = { id -> cancel(); id },
                enqueue = { id, value -> queued.add(id to value) },
            )
        }
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(queued.isEmpty())
    }

    private fun downloadWhile(change: () -> Unit) = runBlocking {
        val head = CompletableDeferred<Unit>()
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            enqueueAccountDownload(
                userId = 1,
                currentUserId = { activeId },
                tokenFor = { id ->
                    assertEquals(1, id)
                    tokens[id]
                },
                prepare = { id ->
                    head.await()
                    id
                },
                enqueue = { id, value -> queued.add(id to value) },
            )
        }
        assertFalse(pending.isCompleted)
        change()
        head.complete(Unit)
        pending.await()
    }

    @Test
    fun `switching accounts during HEAD skips enqueue even when both accounts exist`() {
        assertFalse(downloadWhile { activeId = 2 })
        assertTrue(queued.isEmpty())
    }

    @Test
    fun `logout during HEAD skips enqueue even if the cached active ID remains`() {
        assertFalse(downloadWhile { tokens.remove(1) })
        assertTrue(queued.isEmpty())
    }

    @Test
    fun `HEAD refresh uses the latest token for the initiating account`() {
        assertTrue(downloadWhile { tokens[1] = token(1, "refreshed") })
        assertEquals(listOf(1 to "refreshed"), queued)
    }

    @Test
    fun `blank or mismatched tokens after HEAD skip enqueue`() {
        assertFalse(downloadWhile { tokens[1] = token(1, " ") })
        tokens[1] = token(1, "original")
        assertFalse(downloadWhile { tokens[1] = tokens.getValue(2) })
        assertTrue(queued.isEmpty())
    }
}
