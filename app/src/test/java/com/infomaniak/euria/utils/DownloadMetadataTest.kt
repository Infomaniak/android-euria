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
    @Test
    fun `encoded filename takes priority in either parameter order`() {
        val plain = "filename=fallback.pdf"
        val encoded = "FileName*=UTF-8'fr'caf%C3%A9%20A+B.pdf"
        for (parameters in listOf("$plain; $encoded", "$encoded; $plain")) {
            assertEquals("caf\u00e9 A+B.pdf", downloadFilename("attachment; $parameters", null, null))
        }
    }

    @Test
    fun `parameter names ignore case and only quoted filenames include semicolons`() {
        assertEquals("file.txt", downloadFilename("attachment; FILENAME=file.txt; size=12", null, null))
        assertEquals("a;b.txt", downloadFilename("attachment; filename=\"a;b.txt\"; size=12", null, null))
        assertEquals("a+b.txt", downloadFilename("attachment; filename=\"a+b.txt\"", null, null))
    }

    @Test
    fun `invalid encoding falls back and decoded names are sanitized`() {
        val malformed = "attachment; filename*=UTF-8''bad%ZZ; filename=plain.txt"
        assertEquals("plain.txt", downloadFilename(malformed, null, null))
        assertEquals("file.txt", downloadFilename("attachment; filename*=UTF-8''..%2Ffile.txt", null, null))
        assertEquals("safe.txt", downloadFilename("attachment; filename*=UTF-8''bad%0A.txt", "safe.txt", null))
    }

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
