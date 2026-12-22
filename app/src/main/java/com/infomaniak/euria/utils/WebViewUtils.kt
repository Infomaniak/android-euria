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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.UUID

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

private const val MAX_DESTINATION_BYTES = 255

internal fun downloadDestinationName(filename: String): String {
    require(filename.isNotBlank() && filename != "." && filename != "..")
    require('/' !in filename && '\\' !in filename)
    val uuid = UUID.randomUUID().toString()
    val destination = "$uuid-$filename"
    if (destination.toByteArray().size <= MAX_DESTINATION_BYTES) return destination

    val dot = filename.lastIndexOf('.')
    if (dot <= 0 || dot == filename.lastIndex) return uuid
    val fallback = uuid + filename.substring(dot)
    return if (fallback.toByteArray().size <= MAX_DESTINATION_BYTES) fallback else uuid
}

internal class DownloadQueue(queueCapacity: Int = 5, private val maxActiveDownloads: Int = 2) {
    private val slots = Semaphore(queueCapacity)
    // Serialize the DownloadManager count through enqueue so two requests cannot claim the last slot.
    private val admission = Mutex()

    fun submit(scope: CoroutineScope, block: suspend () -> Unit): Boolean {
        if (!slots.tryAcquire()) return false
        scope.launch(Dispatchers.IO) {
            admission.withLock { block() }
        }.invokeOnCompletion { slots.release() }
        return true
    }

    fun occupiesSlot(status: Int, reason: Int): Boolean = when (status) {
        DownloadManager.STATUS_PENDING, DownloadManager.STATUS_RUNNING -> true
        DownloadManager.STATUS_PAUSED -> reason != DownloadManager.PAUSED_WAITING_TO_RETRY
        else -> false
    }

    fun canStart(activeCount: Int): Boolean = activeCount < maxActiveDownloads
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
        val requestUrl = downloadUrl.newBuilder().fragment(null).build()
        val accepted = downloadQueue.submit(scope) {
            if (!tryEnqueueDownload(requestUrl, userId, suggestedFilename)) return@submit
            withContext(Dispatchers.Main) {
                Toast.makeText(context, R.string.downloadStarted, Toast.LENGTH_SHORT).show()
            }
        }
        if (!accepted) SentryLog.w("WebViewUtils", "Download queue full")
    }

    private suspend fun tryEnqueueDownload(requestUrl: HttpUrl, userId: Int, suggestedFilename: String?): Boolean {
        try {
            val manager = availableDownloadManager() ?: return false
            val started = enqueueAccountDownload(
                userId = userId,
                currentUserId = { AccountUtils.currentUserId },
                tokenFor = { AccountUtils.getUserById(it)?.apiToken },
                prepare = { id -> resolveDownloadFilename(requestUrl, id, suggestedFilename) },
            ) { filename, accessToken ->
                val request = buildDownloadRequest(requestUrl, filename)
                request.addRequestHeader("Authorization", "Bearer $accessToken")
                if (manager.enqueue(request) < 0) throw IOException("DownloadManager rejected request")
            }
            if (!started) SentryLog.w("WebViewUtils", "Skipped download because the initiating account is no longer valid")
            return started
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            SentryLog.w("WebViewUtils", "Failed to prepare or enqueue download")
        } catch (_: UnsafeDownloadRedirect) {
            SentryLog.w("WebViewUtils", "Blocked unsafe or excessive download redirects")
        } catch (_: SecurityException) {
            SentryLog.e("WebViewUtils", "Download permission denied")
        } catch (_: IllegalArgumentException) {
            SentryLog.e("WebViewUtils", "Invalid download request")
        } catch (_: IllegalStateException) {
            SentryLog.e("WebViewUtils", "Download initialization unavailable")
        } catch (_: SQLException) {
            SentryLog.e("WebViewUtils", "Database error during download initialization")
        }
        return false
    }

    private fun availableDownloadManager(): DownloadManager? {
        val manager = context.getSystemService(DownloadManager::class.java) ?: run {
            SentryLog.e("WebViewUtils", "DownloadManager unavailable")
            return null
        }
        val statuses = DownloadManager.STATUS_PENDING or DownloadManager.STATUS_RUNNING or DownloadManager.STATUS_PAUSED
        val activeCount = manager.query(DownloadManager.Query().setFilterByStatus(statuses))?.use { cursor ->
            val status = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
            val reason = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)
            var count = 0
            while (cursor.moveToNext()) {
                if (downloadQueue.occupiesSlot(cursor.getInt(status), cursor.getInt(reason))) count++
            }
            count
        }
        if (activeCount == null) {
            SentryLog.e("WebViewUtils", "Could not query active downloads")
            return null
        }
        if (!downloadQueue.canStart(activeCount)) {
            SentryLog.w("WebViewUtils", "No available DownloadManager slot")
            return null
        }
        return manager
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
            // DownloadManager appends the subpath as an already-encoded URI segment.
            setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, Uri.encode(downloadDestinationName(filename)))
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
