/*
 * Infomaniak Euria - Android
 * Copyright (C) 2025-2026 Infomaniak Network SA
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.infomaniak.euria.utils

import android.Manifest
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.SQLException
import android.net.Uri
import android.os.Environment
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebView
import android.widget.Toast
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.os.ConfigurationCompat
import androidx.webkit.URLUtilCompat
import com.infomaniak.core.login.ApiToken
import com.infomaniak.core.network.utils.await
import com.infomaniak.core.sentry.SentryLog
import com.infomaniak.core.ui.view.utils.toDp
import com.infomaniak.euria.EURIA_MAIN_URL
import com.infomaniak.euria.MainActivity.Companion.EXTRA_QUERY
import com.infomaniak.euria.R
import com.infomaniak.euria.utils.extensions.isTrustedOrigin
import com.infomaniak.euria.utils.extensions.trustedDownloadUrlOrNull
import com.infomaniak.euria.webview.CustomWebChromeClient
import com.infomaniak.euria.webview.JavascriptBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.nio.file.Files

// Skip quoted strings so embedded semicolons cannot introduce a filename* parameter.
private val dispositionValues = Regex("""("(?:[^"\\]++|\\.)*+")|;\s*filename\*\s*=\s*[^;\s]+""", RegexOption.IGNORE_CASE)

internal fun downloadFilename(contentDisposition: String?, suggestedFilename: String?, lastPathSegment: String?): String {
    val headerFilename = contentDisposition?.let { header ->
        // WebKit 1.14 decodes a literal '+' in filename* as "2b" instead of "+".
        val normalized = dispositionValues.replace(header) { match ->
            if (match.groups[1] != null) match.value else match.value.replace("+", "%2B")
        }
        URLUtilCompat.getFilenameFromContentDisposition(normalized)
    }
    return sequenceOf(headerFilename, suggestedFilename, lastPathSegment)
        .filterNotNull()
        .map { it.substringAfterLast('/').substringAfterLast('\\').trim() }
        .firstOrNull { it.isNotEmpty() && it != "." && it != ".." && it.none(Char::isISOControl) }
        ?: "download"
}

internal fun allocateDownloadDestination(downloads: File, filename: String): File {
    require(filename.isNotEmpty() && filename != "." && filename != ".." && File(filename).name == filename)
    // Reserve the directory atomically; DownloadManager must create the file itself.
    return Files.createTempDirectory(downloads.toPath(), "download-").resolve(filename).toFile()
}

internal data class DownloadKey(val userId: Int, val url: HttpUrl)

internal class DownloadQueue(private val queueCapacity: Int = 5, private val maxActiveDownloads: Int = 2) {
    private val pending = mutableSetOf<DownloadKey>()
    // Serialize the DownloadManager count through enqueue so two requests cannot claim the last slot.
    private val admission = Mutex()

    fun submit(scope: CoroutineScope, key: DownloadKey, block: suspend () -> Unit): Boolean {
        synchronized(pending) {
            if (pending.size >= queueCapacity || !pending.add(key)) return false
        }
        scope.launch(Dispatchers.IO) {
            admission.withLock { block() }
        }.invokeOnCompletion { synchronized(pending) { pending.remove(key) } }
        return true
    }

    fun canStart(url: HttpUrl, activeUrls: List<String>): Boolean =
        activeUrls.size < maxActiveDownloads && url.toString() !in activeUrls
}

private val downloadQueue = DownloadQueue()

internal class UnsafeDownloadRedirect : SecurityException()

// Only HEAD is controlled here. DownloadManager handles GET redirects independently.
internal suspend fun downloadHead(client: OkHttpClient, origin: HttpUrl): Response {
    val http = client.newBuilder().followRedirects(false).followSslRedirects(false).build()
    var url = origin
    repeat(6) {
        val response = http.newCall(Request.Builder().url(url).head().build()).await()
        if (!response.isRedirect) return response
        url = response.use {
            val target = it.header("Location")?.let(url::resolve) ?: throw UnsafeDownloadRedirect()
            if (!target.isTrustedOrigin(origin) || target.username.isNotEmpty() || target.password.isNotEmpty()) {
                throw UnsafeDownloadRedirect()
            }
            target
        }
    }
    throw UnsafeDownloadRedirect()
}

internal suspend fun downloadContentDisposition(
    onFailure: () -> Unit,
    head: suspend () -> Response,
): String? = try {
    head().use { response ->
        if (response.isSuccessful) response.header("Content-Disposition") else {
            onFailure()
            null
        }
    }
} catch (_: IOException) {
    currentCoroutineContext().ensureActive()
    onFailure()
    null
}

internal suspend fun <T> enqueueAccountDownload(
    userId: Int,
    currentUserId: () -> Int,
    tokenFor: suspend (Int) -> ApiToken?,
    prepare: suspend (Int) -> T,
    enqueue: (T, String) -> Unit,
): Boolean {
    suspend fun activeToken(): String? {
        val token = tokenFor(userId) ?: return null
        return token.accessToken.takeIf { it.isNotBlank() && token.userId == userId && currentUserId() == userId }
    }

    activeToken() ?: return false
    val request = prepare(userId)
    // HEAD can refresh the token or outlive the initiating account.
    val accessToken = activeToken() ?: return false
    currentCoroutineContext().ensureActive()
    enqueue(request, accessToken)
    return true
}

class WebViewUtils(
    private val context: Context,
    private val scope: CoroutineScope,
    val javascriptBridge: JavascriptBridge,
) {

    private val cookieManager by lazy { CookieManager.getInstance() }

    var webView: WebView? = null

    fun setUserLanguageToCookie() {
        val currentLocale = ConfigurationCompat.getLocales(context.resources.configuration).get(0)?.language ?: "en"
        cookieManager.setCookie(EURIA_MAIN_URL.toHttpUrl().host, "USER-LANGUAGE=${currentLocale}")
    }

    fun setTokenToCookie(token: String?) {
        if (token != null) cookieManager.setCookie(EURIA_MAIN_URL.toHttpUrl().host, "USER-TOKEN=${token}")
    }

    fun applySafeAreaInsets(
        webView: WebView,
        insets: WindowInsets,
        density: Density,
        layoutDirection: LayoutDirection,
    ) {
        val top = insets.getTop(density).toDp(webView)
        val right = insets.getRight(density, layoutDirection).toDp(webView)
        val left = insets.getLeft(density, layoutDirection).toDp(webView)

        val script = """
        (function() {
            var styleTag = document.getElementById("$CSS_TAG_ID");
            
            if (!styleTag) {
                styleTag = document.createElement("style");
                styleTag.id = "$CSS_TAG_ID";
                document.head.appendChild(styleTag);
            }
            
            styleTag.textContent = `
                :root {
                    --safe-area-inset-top: ${top}px;
                    --safe-area-inset-left: ${left}px;
                    --safe-area-inset-right: ${right}px;
                    --safe-area-inset-bottom: 0px;
                }
            `;
        })();
    """.trimIndent()

        webView.evaluateJavascript(script, null)
    }

    fun updateWebViewQueryFrom(intent: Intent, updateWebViewQuery: (String) -> Unit) {
        val query = intent.getStringExtra(EXTRA_QUERY)
            ?: getProcessedDeeplinkUrl(intent)?.let { deeplinkUrl ->
                deeplinkUrl.substringAfter(deeplinkUrl.toHttpUrl().host)
            }
            ?: return

        updateWebViewQuery(query)
    }

    private fun getProcessedDeeplinkUrl(intent: Intent): String? {
        val deeplinkUri = intent.data ?: return null
        val deeplinkPath = deeplinkUri.path ?: return null
        return when {
            deeplinkUri.host?.startsWith("euria") == true -> deeplinkUri.toString()
            else -> parseKSuiteDeeplink(deeplinkPath)
        }
    }

    private fun parseKSuiteDeeplink(deeplink: String): String {
        return when {
            deeplink.endsWith("euria") -> EURIA_MAIN_URL
            deeplink.startsWith("/all") -> "$EURIA_MAIN_URL/${deeplink.substringAfter("euria/")}"
            else -> "$EURIA_MAIN_URL/${deeplink.replace("/euria", "")}"
        }
    }

    fun startDownloadAsync(url: String, userId: Int, suggestedFilename: String? = null) {
        val downloadUrl = url.trustedDownloadUrlOrNull() ?: run {
            SentryLog.w("WebViewUtils", "Blocked an untrusted download URL")
            return
        }
        val key = DownloadKey(userId, downloadUrl.newBuilder().fragment(null).build())
        val accepted = downloadQueue.submit(scope, key) {
            try {
                val manager = context.getSystemService(DownloadManager::class.java)
                    ?: run {
                        SentryLog.e("WebViewUtils", "DownloadManager unavailable")
                        return@submit
                    }
                val statuses = DownloadManager.STATUS_PENDING or DownloadManager.STATUS_RUNNING or DownloadManager.STATUS_PAUSED
                val active = manager.query(DownloadManager.Query().setFilterByStatus(statuses))?.use { cursor ->
                    val uri = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_URI)
                    buildList {
                        while (cursor.moveToNext()) add(cursor.getString(uri))
                    }
                }
                if (active == null) {
                    SentryLog.e("WebViewUtils", "Could not query active downloads")
                    return@submit
                }
                if (!downloadQueue.canStart(key.url, active)) {
                    SentryLog.w("WebViewUtils", "Download already requested or no available DownloadManager slot")
                    return@submit
                }
                val started = enqueueAccountDownload(
                    userId = userId,
                    currentUserId = { AccountUtils.currentUserId },
                    tokenFor = { AccountUtils.getUserById(it)?.apiToken },
                    prepare = { id -> resolveDownloadFilename(key.url, id, suggestedFilename) },
                ) { filename, accessToken ->
                    val request = buildDownloadRequest(key.url, filename)
                    request.addRequestHeader("Authorization", "Bearer $accessToken")
                    val downloads = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                        ?: throw IOException("Download directory unavailable")
                    val destination = allocateDownloadDestination(downloads, filename)
                    var enqueued = false
                    try {
                        request.setDestinationUri(Uri.fromFile(destination))
                        if (manager.enqueue(request) < 0) throw IOException("DownloadManager rejected request")
                        enqueued = true
                    } finally {
                        if (!enqueued && destination.parentFile?.delete() == false) {
                            SentryLog.w("WebViewUtils", "Could not remove unused download directory")
                        }
                    }
                }
                if (!started) {
                    SentryLog.w("WebViewUtils", "Skipped download because the initiating account is no longer valid")
                    return@submit
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                SentryLog.w("WebViewUtils", "Failed to prepare or enqueue download")
                return@submit
            } catch (_: UnsafeDownloadRedirect) {
                SentryLog.w("WebViewUtils", "Blocked unsafe or excessive download redirects")
                return@submit
            } catch (_: SecurityException) {
                SentryLog.e("WebViewUtils", "Download permission denied")
                return@submit
            } catch (_: IllegalArgumentException) {
                SentryLog.e("WebViewUtils", "Invalid download request")
                return@submit
            } catch (_: IllegalStateException) {
                SentryLog.e("WebViewUtils", "Download initialization unavailable")
                return@submit
            } catch (_: SQLException) {
                SentryLog.e("WebViewUtils", "Database error during download initialization")
                return@submit
            }
            withContext(Dispatchers.Main) {
                Toast.makeText(context, R.string.downloadStarted, Toast.LENGTH_SHORT).show()
            }
        }
        if (!accepted) SentryLog.w("WebViewUtils", "Download already queued or queue full")
    }

    private suspend fun resolveDownloadFilename(
        downloadUrl: HttpUrl,
        userId: Int,
        suggestedFilename: String?,
    ): String {
        val uri = downloadUrl.toString().toUri()
        val httpClient = AccountUtils.getHttpClient(userId)
        val contentDisposition = downloadContentDisposition(
            onFailure = { SentryLog.w("WebViewUtils", "Download metadata unavailable; using fallback filename") },
        ) {
            downloadHead(httpClient, downloadUrl)
        }

        return downloadFilename(contentDisposition, suggestedFilename, uri.lastPathSegment)
    }

    private fun buildDownloadRequest(downloadUrl: HttpUrl, filename: String): DownloadManager.Request {
        return DownloadManager.Request(downloadUrl.toString().toUri()).apply {
            setTitle(filename)
            setAllowedNetworkTypes(DownloadManager.Request.NETWORK_MOBILE or DownloadManager.Request.NETWORK_WIFI)
            // API 37 AOSP DownloadManager has a bug where the in-progress notification stays at 0% after the completion
            // notification shows up, and is never discarded.
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
        }
    }

    fun getCustomWebChromeClient(
        filePathCallback: (ValueCallback<Array<out Uri>>) -> Unit,
        launchMediaChooser: (Boolean) -> Unit,
        microphonePermissionRequest: (PermissionRequest?) -> Unit,
    ): CustomWebChromeClient {
        return CustomWebChromeClient(
            onShowFileChooser = { filePathCallback, _ ->
                filePathCallback(filePathCallback)
                launchMediaChooser(true)
                true
            },
            onRequestMicrophonePermission = { permissionRequest ->
                val hasRecordAudioPermission = hasPermission(Manifest.permission.RECORD_AUDIO)
                val hasModifyAudioPermission = hasPermission(Manifest.permission.MODIFY_AUDIO_SETTINGS)

                if (hasRecordAudioPermission && hasModifyAudioPermission) {
                    permissionRequest.grant(permissionRequest.resources)
                    microphonePermissionRequest(null)
                } else {
                    microphonePermissionRequest(permissionRequest)
                }
            },
        )
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    companion object {
        // This tag is named like that just to have a unique identifier but the Web page does not rely on it
        const val CSS_TAG_ID = "mobile-inset-style"
    }
}
