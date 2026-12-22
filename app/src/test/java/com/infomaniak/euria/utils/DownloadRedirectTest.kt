package com.infomaniak.euria.utils

import com.infomaniak.core.login.ApiToken
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class DownloadRedirectTest {
    private val address = InetSocketAddress("127.0.0.1", 0)
    private val certificate = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
    private val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
    private val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
    private val client = OkHttpClient.Builder()
        .sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager)
        .addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().header("Authorization", "Bearer test-only").build())
        }
        .build()

    private fun httpsServer() = HttpsServer.create(address, 0).apply {
        httpsConfigurator = HttpsConfigurator(serverTls.sslContext())
    }

    @Test
    fun `different HTTPS origin never receives a request`() = checkRedirect("https")

    @Test
    fun `HTTP downgrade never receives a request`() = checkRedirect("http")

    private fun checkRedirect(scheme: String) {
        val origin = httpsServer()
        val target = if (scheme == "https") httpsServer() else HttpServer.create(address, 0)
        val requests = CopyOnWriteArrayList<Pair<String, String?>>()
        val targetHits = AtomicInteger()
        target.createContext("/") {
            targetHits.incrementAndGet()
            it.sendResponseHeaders(200, -1)
            it.close()
        }
        origin.createContext("/") {
            requests.add(it.requestMethod to it.requestHeaders.getFirst("Authorization"))
            val first = it.requestURI.path == "/download"
            val location = if (first) "/next" else "$scheme://127.0.0.1:${target.address.port}/file"
            it.responseHeaders.set("Location", location)
            it.sendResponseHeaders(if (first) 302 else 307, -1)
            it.close()
        }
        origin.start()
        target.start()
        try {
            val url = "https://127.0.0.1:${origin.address.port}/download".toHttpUrl()
            runBlocking {
                enqueueAccountDownload(
                    userId = 1,
                    currentUserId = { 1 },
                    tokenFor = { ApiToken(accessToken = "test-only", tokenType = "Bearer", userId = it) },
                    prepare = {
                        downloadContentDisposition({ fail("Unsafe redirect treated as missing metadata") }) {
                            downloadHead(client, url)
                        }
                    },
                    enqueue = { _, _ -> fail("Unsafe download enqueued") },
                )
            }
            fail("Expected redirect rejection")
        } catch (_: UnsafeDownloadRedirect) {
            assertEquals(0, targetHits.get())
            assertEquals(List(2) { "HEAD" to "Bearer test-only" }, requests)
        } finally {
            target.stop(0)
            origin.stop(0)
        }
    }
}
