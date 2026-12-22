package com.infomaniak.euria.utils

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

class DownloadMetadataTest {
    private val disposition = "attachment; filename=\"report.pdf\""

    private fun response(code: Int) = Response.Builder()
        .request(Request.Builder().url("https://example.test/download").head().build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("HEAD")
        .header("Content-Disposition", disposition)
        .body("".toResponseBody())
        .build()

    @Test
    fun `only successful HEAD responses supply metadata`() = runBlocking {
        var failures = 0
        assertEquals(disposition, downloadContentDisposition({ failures++ }) { response(200) })
        assertNull(downloadContentDisposition({ failures++ }) { response(405) })
        assertNull(downloadContentDisposition({ failures++ }) { throw IOException() })
        assertEquals(2, failures)
    }

    @Test(expected = CancellationException::class)
    fun `HEAD cancellation propagates without reporting a metadata failure`() {
        runBlocking {
            downloadContentDisposition({ error("Unexpected fallback") }) { throw CancellationException() }
        }
    }
}
