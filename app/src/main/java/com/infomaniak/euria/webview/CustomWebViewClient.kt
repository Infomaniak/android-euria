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
package com.infomaniak.euria.webview

import android.annotation.SuppressLint
import android.content.Intent
import android.net.http.SslError
import android.os.SystemClock
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.net.toUri
import com.infomaniak.core.common.extensions.goToAppStore
import com.infomaniak.euria.BuildConfig
import com.infomaniak.euria.EURIA_MAIN_URL
import com.infomaniak.euria.utils.extensions.getRedirectDownloadLinksScript
import com.infomaniak.euria.utils.extensions.trustedDownloadUrlOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl

private const val DOWNLOAD_COOLDOWN_MS = 1_500L
private const val FILENAME_FRAGMENT = "euria-filename="

class CustomWebViewClient(
    private val onPageSuccessfullyLoaded: (WebView) -> Unit,
    private val onDownloadRequest: (url: String, suggestedFilename: String?) -> Unit = { _, _ -> },
) : WebViewClient() {

    private var hasReceivedError = false

    private val recentDownloads = mutableMapOf<String, Long>()

    @SuppressLint("WebViewClientOnReceivedSslError")
    override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
        if (BuildConfig.DEBUG) handler.proceed()
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val url = request.url.toString()
        val host = request.url.host
        val euriaOrigin = EURIA_MAIN_URL.toHttpUrl()

        if (url.startsWith("intent://")) {
            return handleIntentUri(view, url)
        }

        if (url.trustedDownloadUrlOrNull(euriaOrigin) != null) {
            val suggestedFilename = request.url.fragment?.takeIf { it.startsWith(FILENAME_FRAGMENT) }
                ?.removePrefix(FILENAME_FRAGMENT)
            triggerDownloadOnce(url.substringBefore('#'), suggestedFilename)
            return true
        }

        return when (host) {
            euriaOrigin.host -> false
            else -> {
                openExternalBrowser(view, request)
                true
            }
        }
    }

    // When a specific feature is not available for a specific version of the app, the web page will display a modal to ask the
    // user to update the app. So in that case, we want to redirect to the store
    private fun handleIntentUri(view: WebView, intentUrl: String): Boolean {
        return runCatching {
            val intent = Intent.parseUri(intentUrl, Intent.URI_INTENT_SCHEME)
            val packageName = intent.`package`
            val fallbackUrl = intent.getStringExtra("browser_fallback_url")

            when {
                !packageName.isNullOrBlank() -> {
                    view.context.goToAppStore(packageName)
                    true
                }
                !fallbackUrl.isNullOrBlank() -> {
                    view.context.startActivity(Intent(Intent.ACTION_VIEW, fallbackUrl.toUri()))
                    true
                }
                else -> false
            }
        }.getOrElse { false }
    }

    private fun triggerDownloadOnce(url: String, suggestedFilename: String?) {
        val now = SystemClock.elapsedRealtime()
        recentDownloads.values.removeAll { now - it >= DOWNLOAD_COOLDOWN_MS }
        if (url in recentDownloads) return

        recentDownloads[url] = now
        onDownloadRequest(url, suggestedFilename)
    }

    override fun onPageFinished(view: WebView, url: String?) {
        super.onPageFinished(view, url)
        val redirectDownloadLinkScript = view.context.getRedirectDownloadLinksScript()
        view.evaluateJavascript(redirectDownloadLinkScript, null)
        if (!hasReceivedError) onPageSuccessfullyLoaded(view)
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        super.onReceivedError(view, request, error)
        if (request.isForMainFrame) hasReceivedError = true
    }

    private fun openExternalBrowser(view: WebView, request: WebResourceRequest) {
        runCatching {
            view.context.startActivity(Intent(Intent.ACTION_VIEW, request.url))
        }
    }
}
