package com.infomaniak.euria.upload

import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class UploadSessionTest {

    private fun request(cookies: String?) = Request.Builder()
        .url("https://example.test/api/1/accounts/1/files")
        .apply { addUploadSession(cookies) }
        .build()

    @Test
    fun `keeps cookies intact and decodes only the matching token once`() {
        val cookies = "session=abc; OTHER-XSRF-TOKEN=wrong; XSRF-TOKEN=a+b%2Bc%2F%253D%3D=; lang=en"
        val request = request(cookies)

        assertEquals(cookies, request.header("Cookie"))
        assertEquals("a+b+c/%3D==", request.header("X-XSRF-TOKEN"))
    }

    @Test
    fun `malformed percent escapes reject the upload before either session header is set`() {
        for (value in listOf("bad%", "bad%2", "bad%ZZ", "valid%20prefix%G1")) {
            for (cookies in listOf("XSRF-TOKEN=$value", "EURIA-API-XSRF-TOKEN=$value; XSRF-TOKEN=fallback")) {
                val builder = Request.Builder().url("https://example.test/api/1/accounts/1/files")
                assertThrows(IllegalArgumentException::class.java) { builder.addUploadSession(cookies) }
                val request = builder.build()
                assertNull(request.header("X-XSRF-TOKEN"))
                assertNull(request.header("Cookie"))
            }
        }
    }

    @Test
    fun `selects the Euria cookie when multiple services have XSRF cookies`() {
        val euria = "EURIA-API-XSRF-TOKEN=a%2Bb%3D"
        val other = "WC-XSRF-TOKEN=wrong; euria_preprod_XSRF-TOKEN=obsolete"
        for (cookies in listOf("$other; $euria", "$euria; $other", "XSRF-TOKEN=wrong; $euria")) {
            val request = request(cookies)
            assertEquals(cookies, request.header("Cookie"))
            assertEquals("a+b=", request.header("X-XSRF-TOKEN"))
        }
    }

    @Test
    fun `only exact case-sensitive names affect selection`() {
        val unrelated = "euria_preprod_XSRF-TOKEN=old; euria-api-xsrf-token=wrong; EURIA-API-XSRF-TOKEN-OLD=other"
        assertNull(request(unrelated).header("X-XSRF-TOKEN"))
        assertEquals("generic", request("$unrelated; XSRF-TOKEN=generic").header("X-XSRF-TOKEN"))
    }

    @Test
    fun `identical duplicates are accepted but conflicts and empty values never trigger fallback`() {
        for (name in listOf("EURIA-API-XSRF-TOKEN", "XSRF-TOKEN")) {
            val fallback = if (name == "XSRF-TOKEN") "" else "; XSRF-TOKEN=generic"
            assertEquals("one", request("$name=one; $name=one$fallback").header("X-XSRF-TOKEN"))
            assertNull(request("$name=one; $name=two$fallback").header("X-XSRF-TOKEN"))
            assertNull(request("$name=$fallback").header("X-XSRF-TOKEN"))
        }
    }

    @Test
    fun `missing cookies leave the request unchanged`() {
        val request = request(null)
        assertNull(request.header("Cookie"))
        assertNull(request.header("X-XSRF-TOKEN"))
    }

    @Test
    fun `missing or empty token does not produce a CSRF header`() {
        for (cookies in listOf("session=abc", "XSRF-TOKEN=; session=abc")) {
            val request = request(cookies)
            assertEquals(cookies, request.header("Cookie"))
            assertNull(request.header("X-XSRF-TOKEN"))
        }
    }
}
