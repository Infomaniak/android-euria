package com.infomaniak.euria.upload

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Test

class UploadRedirectTest {
    @Test
    fun `upload redirects never send a request to another origin`() {
        val client = createUploadClient("test-only")
        val cookies = "session=example; XSRF-TOKEN=example%2Btoken"
        MockWebServer().use { origin ->
            MockWebServer().use { target ->
                origin.start()
                target.start()
                val request = Request.Builder()
                    .url(origin.url("/api/1/accounts/1/files"))
                    .post(MultipartBody.Builder().setType(MultipartBody.FORM)
                        .addFormDataPart("file", "test.txt", "example".toRequestBody())
                        .build())
                    .apply { addUploadSession(cookies) }
                    .build()

                for (status in listOf(301, 302, 303, 307, 308)) {
                    origin.enqueue(MockResponse.Builder().code(status).addHeader("Location", target.url("/other")).build())
                    target.enqueue(MockResponse())
                    client.newCall(request).execute().use { response ->
                        assertEquals(0, target.requestCount)
                        assertEquals(status, response.code)
                    }
                    val upload = origin.takeRequest()
                    assertEquals("POST", upload.method)
                    assertEquals(cookies, upload.headers["Cookie"])
                    assertEquals("Bearer test-only", upload.headers["Authorization"])
                    assertEquals("example+token", upload.headers["X-XSRF-TOKEN"])
                }
            }
        }
    }
}
