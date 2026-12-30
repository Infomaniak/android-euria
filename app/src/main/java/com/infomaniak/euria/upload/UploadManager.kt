/*
 * Infomaniak Euria - Android
 * Copyright (C) 2025 Infomaniak Network SA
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

package com.infomaniak.euria.upload

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.WebView
import com.infomaniak.core.auth.models.user.User
import com.infomaniak.core.common.cancellable
import com.infomaniak.core.network.utils.await
import com.infomaniak.core.network.utils.bodyAsStringOrNull
import com.infomaniak.core.sentry.SentryLog
import com.infomaniak.euria.R
import com.infomaniak.euria.data.api.ApiRoutes
import com.infomaniak.euria.data.models.js.FileInfo
import com.infomaniak.euria.data.models.js.FileUploadErrorJsResponse
import com.infomaniak.euria.data.models.js.FileUploadSucceedJsResponse
import com.infomaniak.euria.data.models.remote.FileUploadResult
import com.infomaniak.euria.di.IoDispatcher
import com.infomaniak.euria.di.MainDispatcher
import com.infomaniak.euria.utils.AccountUtils.requestCurrentUser
import com.infomaniak.euria.utils.OkHttpClientProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import com.infomaniak.core.common.R as RCore

internal fun createUploadClient(apiToken: String): OkHttpClient =
    OkHttpClientProvider.getOkHttpClientProvider(apiToken)
        .newBuilder()
        // Never forward the WebView session headers to a redirect target.
        .followRedirects(false)
        .writeTimeout(1, TimeUnit.MINUTES)
        .readTimeout(1, TimeUnit.MINUTES)
        .build()

// Production and preproduction use the same case-sensitive cookie name.
private const val EURIA_XSRF_COOKIE = "EURIA-API-XSRF-TOKEN"

internal fun Request.Builder.addUploadSession(cookies: String?) {
    if (cookies.isNullOrBlank()) return

    val entries = cookies.split(';')
        .map { it.trim() }
        .filter { '=' in it }
    val token = entries.filter { it.substringBefore('=') == EURIA_XSRF_COOKIE }
        .ifEmpty { entries.filter { it.substringBefore('=') == "XSRF-TOKEN" } }
        .map { it.substringAfter('=') }.distinct().singleOrNull()

    if (!token.isNullOrBlank()) {
        // Cookie values are percent-encoded, not form data: a literal '+' must stay intact.
        header("X-XSRF-TOKEN", URLDecoder.decode(token.replace("+", "%2B"), "UTF-8"))
    }
    header("Cookie", cookies)
}

@Singleton
class UploadManager @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @MainDispatcher private val mainDispatcher: CoroutineDispatcher,
) {
    private val uploadJobs = mutableMapOf<String, Job>()
    private val jsonParser = Json { ignoreUnknownKeys = true }

    suspend fun prepareCameraFile(uri: Uri, onError: (String) -> Unit): Boolean = withContext(ioDispatcher) {
        try {
            resizeCameraImage(context.contentResolver, uri)
            true
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            SentryLog.w(TAG, "Camera resize failed: ${exception::class.simpleName}")
            showHandoffError(onError, context.getString(RCore.string.anErrorHasOccurred))
            false
        } catch (error: OutOfMemoryError) {
            SentryLog.w(TAG, "Camera resize failed: OutOfMemoryError")
            showHandoffError(onError, context.getString(RCore.string.anErrorHasOccurred))
            false
        }
    }

    suspend fun uploadCameraFile(webView: WebView?, uri: Uri, onError: (String) -> Unit) = withContext(ioDispatcher) {
        try {
            val originalFileSize = getFileInfo(uri).fileSize
            if (!prepareCameraFile(uri, onError)) return@withContext
            val fileInfo = getFileInfo(uri)
            SentryLog.i(TAG, "Camera upload started: ${fileInfo.fileSize} bytes (original=$originalFileSize)")
            uploadFiles(
                webView = webView,
                uris = listOf(uri),
                onError = onError,
                defaultMimeType = "image/jpeg",
                defaultFileName = fileInfo.fileName ?: "camera.jpeg",
                allowWebHandoff = false,
            )
        } finally {
            val deleted = context.contentResolver.delete(uri, null, null)
            SentryLog.i(TAG, "Camera temporary file cleanup: ${deleted > 0}")
        }
    }

    suspend fun isGuestMode(webView: WebView?): Boolean = withContext(ioDispatcher) {
        getValidOrganizationId(webView) == null || requestCurrentUser() == null
    }

    suspend fun uploadFiles(
        webView: WebView?,
        uris: List<Uri>,
        onError: (String) -> Unit = {},
        defaultMimeType: String? = null,
        defaultFileName: String = "file",
        allowWebHandoff: Boolean = true,
    ) = withContext(ioDispatcher) {
        val organizationId = getValidOrganizationId(webView)
        val currentUser = requestCurrentUser()
        if (organizationId == null || currentUser == null) {
            if (allowWebHandoff) {
                uris.forEach { uri ->
                    handOffFileToWebView(webView, uri, onError, defaultMimeType, defaultFileName)
                }
            } else {
                showHandoffError(onError, context.getString(RCore.string.anErrorHasOccurred))
            }
            return@withContext
        }
        val tasks = createUploadTasks(uris)
        uploadAttachments(webView, tasks, organizationId, currentUser)
    }

    private suspend fun handOffFileToWebView(
        webView: WebView?,
        uri: Uri,
        onError: (String) -> Unit,
        defaultMimeType: String?,
        defaultFileName: String,
    ) {
        if (webView == null) {
            SentryLog.w(TAG, "WebView handoff aborted: no WebView")
            showHandoffError(onError, context.getString(RCore.string.anErrorHasOccurred))
            return
        }
        val fileInfo = try {
            getFileInfo(uri)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            SentryLog.w(TAG, "WebView handoff aborted: unable to read metadata", exception)
            showHandoffError(onError, context.getString(RCore.string.anErrorHasOccurred))
            return
        }
        SentryLog.i(TAG, "WebView handoff file size: ${fileInfo.fileSize}")
        if (fileInfo.fileSize?.let { it > MAX_WEB_HANDOFF_BYTES } == true) {
            SentryLog.w(TAG, "WebView handoff aborted: image exceeds handoff limit")
            showHandoffError(onError, context.getString(R.string.cameraImageTooLarge))
            return
        }
        val encodedFile = try {
            readCappedBytes(uri)
        } catch (exception: HandoffTooLargeException) {
            SentryLog.w(TAG, "WebView handoff aborted: image exceeds handoff limit")
            showHandoffError(onError, context.getString(R.string.cameraImageTooLarge))
            return
        } catch (exception: Exception) {
            SentryLog.w(TAG, "WebView handoff aborted: unable to read image", exception)
            showHandoffError(onError, context.getString(RCore.string.anErrorHasOccurred))
            return
        }
        if (encodedFile == null) {
            SentryLog.w(TAG, "WebView handoff aborted: unable to open image")
            showHandoffError(onError, context.getString(RCore.string.anErrorHasOccurred))
            return
        }
        val script = """
            (() => {
              try {
                const binary = atob(${jsonParser.encodeToString(encodedFile)});
                const bytes = Uint8Array.from(binary, char => char.charCodeAt(0));
                const file = new File(
                  [bytes],
                  ${jsonParser.encodeToString(fileInfo.fileName ?: fallbackFileName(uri, defaultFileName))},
                  {type: ${jsonParser.encodeToString(fileInfo.type ?: defaultMimeType ?: "application/octet-stream")}}
                );
                // shortcut: DOM file-input fallback is fragile; replace with a named WebView contract when available.
                const input = document.querySelector('input[type="file"]');
                if (!input) return false;
                const transfer = new DataTransfer();
                transfer.items.add(file);
                input.files = transfer.files;
                input.dispatchEvent(new Event("change", {bubbles: true}));
                return true;
              } catch (_) {
                return false;
              }
            })()
        """.trimIndent()
        val handedOff = withContext(mainDispatcher) { webView.executeJSFunction(script) == "true" }
        SentryLog.i(TAG, "WebView handoff result: $handedOff")
        if (!handedOff) showHandoffError(onError, context.getString(RCore.string.anErrorHasOccurred))
    }

    private fun fallbackFileName(uri: Uri, default: String): String =
        uri.lastPathSegment?.takeIf { segment -> segment.any { character -> !character.isDigit() } } ?: default

    private fun readCappedBytes(uri: Uri): String? = context.contentResolver.openInputStream(uri)?.use { input ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_WEB_HANDOFF_BYTES) throw HandoffTooLargeException()
            output.write(buffer, 0, read)
        }
        Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
    }

    private suspend fun showHandoffError(onError: (String) -> Unit, message: String) {
        withContext(mainDispatcher) { onError(message) }
    }

    private suspend fun uploadAttachments(
        webView: WebView?,
        tasks: List<UploadTask>,
        organizationId: String,
        currentUser: User,
    ) {

        val allFilesInfo = tasks.map { it.fileInfo }
        val acceptedFilesInfo = prepareFilesForUpload(webView, allFilesInfo)
        SentryLog.i(TAG, "WebView accepted ${acceptedFilesInfo.size}/${allFilesInfo.size} file(s)")
        if (acceptedFilesInfo.isEmpty()) return

        val acceptedFileIds = acceptedFilesInfo.map { it.localId }.toSet()
        val validTasks = tasks.filter { it.fileInfo.localId in acceptedFileIds }

        val okHttpClient = createUploadClient(currentUser.apiToken.accessToken)

        coroutineScope {
            // We want to limit parallel uploads in case big files are selected for two reasons:
            // 1. Because we load the entire file in memory (for now, for simpler JS interop)
            // 2. We favor quicker WebPage files preview over uploads speed
            val semaphore = Semaphore(2)
            validTasks.forEach { task ->
                uploadJobs[task.fileInfo.localId] = launch {
                    semaphore.withPermit {
                        uploadAttachment(
                            task = task,
                            okHttpClient = okHttpClient,
                            fileInfo = task.fileInfo,
                            organizationId = organizationId,
                            jsonParser = jsonParser,
                            webView = webView,
                        )

                    }
                }
            }
        }
        uploadJobs.clear()
    }

    private fun getByteArrayFrom(task: UploadTask): ByteArray? = when (task.data) {
        is UploadTask.Data.Reference -> {
            context.contentResolver.openInputStream(task.data.uri)?.use { inputStream ->
                inputStream.readBytes()
            }
        }
    }

    fun cancelUpload(localId: String) {
        uploadJobs[localId]?.cancel()
    }

    private suspend fun uploadAttachment(
        task: UploadTask,
        okHttpClient: OkHttpClient,
        fileInfo: FileInfo,
        organizationId: String,
        jsonParser: Json,
        webView: WebView?,
    ) {
        runCatching {
            val uploadFileResponse = uploadFile(
                info = fileInfo,
                byteArray = getByteArrayFrom(task)!!,
                organizationId = organizationId,
                okHttpClient = okHttpClient,
            )

            sendUploadResultToWebView(
                result = uploadFileResponse,
                jsonParser = jsonParser,
                fileInfo = fileInfo,
                webView = webView,
            )
        }.cancellable().onFailure {
            SentryLog.w(TAG, "Upload failed: ${it::class.simpleName}")
            sendFileUploadError(fileInfo, "", webView, jsonParser)
        }
    }


    private suspend fun sendUploadResultToWebView(
        result: Response,
        jsonParser: Json,
        fileInfo: FileInfo,
        webView: WebView?,
    ) {
        SentryLog.i(TAG, "Upload response received: HTTP ${result.code}")
        val bodyResult = result.bodyAsStringOrNull()
        if (result.isSuccessful && bodyResult != null) {
            sendFileUploadDone(jsonParser, bodyResult, fileInfo, webView)
        } else {
            sendFileUploadError(fileInfo, bodyResult, webView, jsonParser)
        }
    }

    private suspend fun sendFileUploadDone(
        jsonParser: Json,
        bodyResult: String,
        fileInfo: FileInfo,
        webView: WebView?
    ) {
        val fileUploadResult = jsonParser.decodeFromString<FileUploadResult>(bodyResult)
        val fileUploadJsResponse = FileUploadSucceedJsResponse(
            localId = fileInfo.localId,
            remoteId = fileUploadResult.fileUploadDetailResult.remoteId,
            fileName = fileUploadResult.fileUploadDetailResult.fileName,
            type = fileUploadResult.fileUploadDetailResult.type,
        )
        withContext(mainDispatcher) {
            SentryLog.i(TAG, "Notifying WebView of upload success")
            webView?.executeJSFunction(
                "fileUploadDone(${jsonParser.encodeToString(fileUploadJsResponse)})"
            )
        }
    }

    private suspend fun sendFileUploadError(
        fileInfo: FileInfo,
        bodyResult: String?,
        webView: WebView?,
        jsonParser: Json
    ) {
        val fileUploadErrorJsResponse =
            FileUploadErrorJsResponse(fileInfo.localId, bodyResult ?: "")
        withContext(mainDispatcher) {
            SentryLog.w(TAG, "Notifying WebView of upload error")
            webView?.executeJSFunction(
                "fileUploadError(${jsonParser.encodeToString(fileUploadErrorJsResponse)})"
            )
        }
    }

    private suspend fun uploadFile(
        info: FileInfo,
        byteArray: ByteArray,
        organizationId: String,
        okHttpClient: OkHttpClient,
    ): Response {
        val form =
            MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    name = "file",
                    filename = info.fileName,
                    body = byteArray.toRequestBody(info.type?.toMediaTypeOrNull()),
                )
                .build()

        val request = getUploadFileRequest(organizationId, form)
        val uploadFileCall = okHttpClient.newCall(request)
        return uploadFileCall.await()
    }

    private fun getUploadFileRequest(organizationId: String, form: MultipartBody): Request {
        val url = ApiRoutes.uploadFile(organizationId)
        val cookies = CookieManager.getInstance().getCookie(url)
        return Request.Builder()
            .url(url)
            .post(form)
            .apply { addUploadSession(cookies) }
            .build()
    }

    private suspend fun prepareFilesForUpload(webView: WebView?, filesInfo: List<FileInfo>): List<FileInfo> {
        var filteredFilesInfo = filesInfo
        withContext(mainDispatcher) {
            val validFilesUUIDString =
                webView?.executeJSFunction("prepareFilesForUpload(${Json.encodeToString(filteredFilesInfo)})")
            SentryLog.i(TAG, "WebView file validation responded: ${validFilesUUIDString != null}")
            val validFilesUUID = Json.decodeFromString<List<String>>(validFilesUUIDString ?: "")
            filteredFilesInfo = filteredFilesInfo.filter { it.localId in validFilesUUID }
        }
        return filteredFilesInfo
    }

    private suspend fun WebView.executeJSFunction(functionName: String) = suspendCancellableCoroutine { continuation ->
        if (continuation.isCancelled) return@suspendCancellableCoroutine

        evaluateJavascript(functionName) {
            continuation.resume(it)
        }
    }

    private fun getFileInfo(uri: Uri): FileInfo {
        var fileName: String? = null
        var fileSize: Long? = null
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex != -1) {
                    fileName = cursor.getString(nameIndex)
                }
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex != -1 && !cursor.isNull(sizeIndex)) {
                    fileSize = cursor.getLong(sizeIndex)
                }
            }
        }
        val type = context.contentResolver.getType(uri)

        return FileInfo(
            localId = UUID.randomUUID().toString(),
            fileName = fileName,
            fileSize = fileSize,
            type = type,
            uri = uri,
        )
    }

    private suspend fun getValidOrganizationId(webView: WebView?): String? {
        val organizationId = withContext(mainDispatcher) {
            webView?.executeJSFunction("getCurrentOrganizationId()")
        }
        SentryLog.i(
            TAG,
            "Organization check: webView=${webView != null}, callbackNull=${organizationId == null}, " +
                "jsNull=${organizationId == "null"}, zero=${organizationId == "0"}",
        )
        if (organizationId == null || organizationId == "null" || organizationId == "0") {
            SentryLog.i(TAG, "No organization available, using WebView handoff")
            return null
        }
        SentryLog.i(TAG, "Organization resolved")
        return organizationId
    }

    private suspend fun createUploadTasks(uris: List<Uri>): List<UploadTask> = withContext(ioDispatcher) {
        uris.map { uri -> UploadTask(getFileInfo(uri), UploadTask.Data.Reference(uri)) }
    }

    private class HandoffTooLargeException : Exception()

    private class UploadTask(val fileInfo: FileInfo, val data: Data) {

        sealed interface Data {
            class Reference(val uri: Uri) : Data
        }
    }

    private companion object {
        const val TAG = "UploadManager"
        const val MAX_WEB_HANDOFF_BYTES = 2_000_000L
    }
}
