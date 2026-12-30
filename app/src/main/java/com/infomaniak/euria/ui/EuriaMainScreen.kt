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

package com.infomaniak.euria.ui

import android.Manifest
import android.net.Uri
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.rememberMultiplePermissionsState
import com.infomaniak.core.inappreview.reviewmanagers.InAppReviewManager
import com.infomaniak.core.network.networking.HttpUtils
import com.infomaniak.core.webview.ui.components.WebView
import com.infomaniak.euria.EURIA_MAIN_URL
import com.infomaniak.euria.EnabledFeature
import com.infomaniak.euria.MainViewModel
import com.infomaniak.euria.ui.components.ReviewAlertDialog
import com.infomaniak.euria.upload.UploadManager
import com.infomaniak.euria.utils.WebViewUtils
import com.infomaniak.euria.utils.extensions.escapeForJavascriptString
import com.infomaniak.euria.utils.extensions.getRedirectDownloadLinksScript
import com.infomaniak.euria.webview.CustomWebViewClient
import com.infomaniak.euria.webview.JavascriptBridge
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

@Composable
fun EuriaMainScreen(
    mainViewModel: MainViewModel,
    inAppReviewManager: InAppReviewManager,
    uploadManager: UploadManager,
    webViewUtils: WebViewUtils,
    token: String?,
    keepSplashScreen: (Boolean) -> Unit,
    finishApp: () -> Unit,
    startCamera: () -> Unit,
    showError: (String) -> Unit,
) {
    webViewUtils.setTokenToCookie(token)

    var currentWebview: WebView? by remember { mutableStateOf(null) }
    val insets = WindowInsets.safeDrawing
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val shouldDisplayReviewDialog by mainViewModel.shouldShowInAppReview.collectAsStateWithLifecycle(initialValue = false)
    val userState by mainViewModel.userState.collectAsStateWithLifecycle()

    // Need this to apply the insets to the WebView when these ones changes
    currentWebview?.let { webViewUtils.applySafeAreaInsets(it, insets, density, layoutDirection) }

    AskMicrophonePermission(mainViewModel)
    ShowFileChooser(mainViewModel, webViewUtils)

    HandleBackHandler(
        hasSeenWebView = { mainViewModel.hasSeenWebView },
        webView = { currentWebview },
        finishApp = finishApp,
    )

    LaunchedEffect(Unit) {
        mainViewModel.isWebAppReady.collectLatest { isWebAppReady ->
            if (isWebAppReady) {
                currentWebview?.evaluateJavascript("enableAppFeatures([${EnabledFeature.getAll()}])", null)

                launch {
                    mainViewModel.filesToShare.receiveAsFlow().collectLatest { files ->
                        // We don't want to add the files to the currently opened conversation.
                        // So we go back to the main screen.
                        currentWebview?.evaluateJavascript("goTo(\"/\")", null)
                        if (files.uris.isNotEmpty()) {
                            if (uploadManager.isGuestMode(currentWebview)) {
                                webViewUtils.handOffFilesToWebView(files.uris, showError)
                            } else {
                                uploadManager.uploadFiles(currentWebview, files.uris, showError)
                            }
                        }
                    }
                }
                launch {
                    mainViewModel.webViewQueries.receiveAsFlow().collect { query ->
                        currentWebview?.evaluateJavascript("goTo(\"${query.escapeForJavascriptString()}\")", null)
                    }
                }
                launch {
                    mainViewModel.cameraLaunchEvents.receiveAsFlow().collect { startCamera() }
                }
            }
        }
    }

    ReviewDialog(shouldDisplayReviewDialog, inAppReviewManager, mainViewModel)

    val scope = rememberCoroutineScope()
    WebView(
        url = EURIA_MAIN_URL,
        modifier = Modifier,
        userAgentString = HttpUtils.getUserAgent,
        domStorageEnabled = true,
        webViewClient = CustomWebViewClient(
            scope = scope,
            onPageSuccessfullyLoaded = { webView ->
                // Waiting to get the WebView to inject CSS
                webViewUtils.applySafeAreaInsets(webView, insets, density, layoutDirection)
                webViewUtils.setupKeyboardDetection(webView, insets, density)
                mainViewModel.hasSeenWebView = true
                keepSplashScreen(false)
            },
            onDownloadRequest = { url, suggestedFilename ->
                val userId = (userState as? MainViewModel.UserState.LoggedIn)?.user?.id
                if (userId != null) {
                    webViewUtils.startDownloadAsync(url, userId, suggestedFilename)
                }
            },
        ),
        webChromeClient = webViewUtils.getCustomWebChromeClient(
            filePathCallback = { webViewUtils.filePathCallback = it },
            launchMediaChooser = { mainViewModel.launchMediaChooser = it },
            microphonePermissionRequest = { mainViewModel.microphonePermissionRequest = it }
        ),
        getWebView = { webView ->
            webView.addJavascriptInterface(webViewUtils.javascriptBridge, JavascriptBridge.NAME)
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                scope.launch {
                    WebViewCompat.addDocumentStartJavaScript(
                        webView,
                        webView.context.getRedirectDownloadLinksScript(),
                        setOf(EURIA_MAIN_URL),
                    )
                }
            }
            currentWebview = webView
            webViewUtils.webView = webView
        },
    )
}

@Composable
private fun ReviewDialog(
    shouldDisplayReviewDialog: Boolean,
    inAppReviewManager: InAppReviewManager,
    mainViewModel: MainViewModel,
) {
    if (shouldDisplayReviewDialog) {
        with(inAppReviewManager) {
            LaunchedEffect(Unit) {
                onReviewDialogShown()
            }
            ReviewAlertDialog(
                onUserWantsToReview = {
                    onUserWantsToReview()
                    mainViewModel.shouldShowInAppReview(false)
                },
                onUserWantsToGiveFeedback = {
                    // Nothing to do here because we don't have a feedback URL yet
                    mainViewModel.shouldShowInAppReview(false)
                },
                onDismiss = {
                    onUserWantsToDismiss()
                    mainViewModel.shouldShowInAppReview(false)
                }
            )
        }
    }
}

@Composable
private fun HandleBackHandler(
    hasSeenWebView: () -> Boolean,
    webView: () -> WebView?,
    finishApp: () -> Unit,
) {
    BackHandler {
        if (hasSeenWebView()) {
            webView()?.evaluateJavascript("window.goBack()", null)
        } else {
            finishApp()
        }
    }
}

@Composable
private fun ShowFileChooser(
    mainViewModel: MainViewModel,
    webViewUtils: WebViewUtils,
) {
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
        onResult = { uris: List<Uri> ->
            webViewUtils.filePathCallback?.onReceiveValue(uris.toTypedArray())
            webViewUtils.filePathCallback = null
            mainViewModel.launchMediaChooser = false
        }
    )

    if (mainViewModel.launchMediaChooser) launcher.launch(arrayOf("*/*"))
}

@OptIn(ExperimentalPermissionsApi::class)
@Composable
private fun AskMicrophonePermission(mainViewModel: MainViewModel) {
    val microphonePermissionState = rememberMultiplePermissionsState(
        permissions = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.MODIFY_AUDIO_SETTINGS)
    )

    LaunchedEffect(mainViewModel.microphonePermissionRequest) {
        mainViewModel.microphonePermissionRequest?.let {
            microphonePermissionState.launchMultiplePermissionRequest()
        }
    }

    LaunchedEffect(microphonePermissionState.allPermissionsGranted) {
        mainViewModel.microphonePermissionRequest?.let { microphonePermissionRequest ->
            if (microphonePermissionState.allPermissionsGranted) {
                microphonePermissionRequest.grant(microphonePermissionRequest.resources)
            } else {
                microphonePermissionRequest.deny()
            }

            mainViewModel.microphonePermissionRequest = null
        }
    }
}
