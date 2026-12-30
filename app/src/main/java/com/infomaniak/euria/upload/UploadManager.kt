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
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.WebView
import com.infomaniak.core.common.cancellable
import com.infomaniak.core.network.utils.await
import com.infomaniak.core.network.utils.bodyAsStringOrNull
import com.infomaniak.core.sentry.SentryLog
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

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

    suspend fun uploadBitmap(webView: WebView?, bitmap: Bitmap) {
        SentryLog.i(TAG, "Camera upload started: ${bitmap.width}x${bitmap.height}, ${bitmap.byteCount} bytes")
        if (requestCurrentUser() == null) {
            handOffBitmapToWebView(webView, bitmap)
            return
        }
        withValidOrganizationId(webView) { organizationId ->
            val tasks = createUploadTasks(bitmap)
            uploadAttachments(webView, tasks, organizationId)
        }
    }

    private suspend fun handOffBitmapToWebView(webView: WebView?, bitmap: Bitmap) {
        if (webView == null) {
            SentryLog.w(TAG, "Camera handoff aborted: no WebView")
            return
        }
        val fileName = getFileInfo(bitmap).fileName ?: "camera.jpeg"
        val encodedBitmap = withContext(ioDispatcher) {
            ByteArrayOutputStream().use { stream ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 100, stream)
                Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
            }
        }
        val script = """
            (() => {
              try {
                const input = document.querySelector('input[type="file"]');
                if (!input) return false;
                const binary = atob(${jsonParser.encodeToString(encodedBitmap)});
                const bytes = Uint8Array.from(binary, char => char.charCodeAt(0));
                const file = new File([bytes], ${jsonParser.encodeToString(fileName)}, {type: "image/jpeg"});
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
        val handedOff = withContext(mainDispatcher) { webView.executeJSFunction(script) }
        SentryLog.i(TAG, "Camera WebView handoff result: $handedOff")
    }

    suspend fun uploadFiles(webView: WebView?, uris: List<Uri>) {
        withValidOrganizationId(webView) { organizationId ->
            val tasks = createUploadTasks(uris)
            uploadAttachments(webView, tasks, organizationId)
        }
    }

    private suspend fun uploadAttachments(
        webView: WebView?,
        tasks: List<UploadTask>,
        organizationId: String
    ) {
        val currentUser = requestCurrentUser() ?: run {
            SentryLog.w(TAG, "Upload aborted: no current user")
            return
        }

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
        is UploadTask.Data.Image -> {
            ByteArrayOutputStream().use { stream ->
                task.data.bitmap.compress(Bitmap.CompressFormat.JPEG, 100, stream)
                stream.toByteArray()
            }
        }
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

    private fun getFileInfo(bitmap: Bitmap): FileInfo {
        val dateFormatter = SimpleDateFormat("yyyyMMdd-HHmmss")
        return FileInfo(
            localId = UUID.randomUUID().toString(),
            fileName = "${dateFormatter.format(Date())}.jpeg",
            fileSize = bitmap.byteCount.toLong(),
            type = "image/jpeg",
        )
    }

    private suspend fun withValidOrganizationId(
        webView: WebView?,
        validOrganizationCallback: suspend (String) -> Unit,
    ) {
        val organizationId = withContext(mainDispatcher) {
            webView?.executeJSFunction("getCurrentOrganizationId()")
        }
        SentryLog.i(
            TAG,
            "Organization check: webView=${webView != null}, callbackNull=${organizationId == null}, " +
                "jsNull=${organizationId == "null"}, zero=${organizationId == "0"}",
        )
        // 0 or null means we're not connected so we don't want to proceed with the files
        // TODO Remove organizationId == "null" when the webPage handles this case properly
        if (organizationId == null || organizationId == "null" || organizationId == "0") {
            SentryLog.w(TAG, "Upload aborted: no valid organization")
            return
        }
        SentryLog.i(TAG, "Organization resolved")

        validOrganizationCallback(organizationId)
    }

    private suspend fun createUploadTasks(uris: List<Uri>): List<UploadTask> = withContext(ioDispatcher) {
        uris.map { uri -> UploadTask(getFileInfo(uri), UploadTask.Data.Reference(uri)) }
    }

    private suspend fun createUploadTasks(bitmap: Bitmap): List<UploadTask> = withContext(ioDispatcher) {
        listOf(UploadTask(getFileInfo(bitmap), UploadTask.Data.Image(bitmap)))
    }

    private class UploadTask(val fileInfo: FileInfo, val data: Data) {

        sealed interface Data {
            class Reference(val uri: Uri) : Data
            class Image(val bitmap: Bitmap) : Data
        }
    }

    private companion object {
        const val TAG = "UploadManager"
    }
}
