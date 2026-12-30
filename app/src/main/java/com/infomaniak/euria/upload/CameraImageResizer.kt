/*
 * Infomaniak Euria - Android
 * Copyright (C) 2026 Infomaniak Network SA
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */

package com.infomaniak.euria.upload

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val MAX_CAMERA_DIMENSION = 2500
private const val JPEG_QUALITY = 90

internal fun resizeCameraImage(contentResolver: ContentResolver, uri: Uri) {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    contentResolver.openInputStream(uri)?.use { input ->
        BitmapFactory.decodeStream(input, null, bounds)
    }
    val width = bounds.outWidth
    val height = bounds.outHeight
    require(width > 0 && height > 0) { "Invalid camera image bounds" }

    val orientation = contentResolver.openInputStream(uri)?.use { input ->
        ExifInterface(input).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } ?: ExifInterface.ORIENTATION_NORMAL
    val swapDimensions = orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
        orientation == ExifInterface.ORIENTATION_TRANSVERSE ||
        orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
        orientation == ExifInterface.ORIENTATION_ROTATE_270
    val (targetWidth, targetHeight) = cameraTargetDimensions(width, height, MAX_CAMERA_DIMENSION, swapDimensions)
    val options = BitmapFactory.Options().apply {
        inSampleSize = cameraSampleSize(width, height, MAX_CAMERA_DIMENSION)
    }

    var decoded: Bitmap? = null
    var transformed: Bitmap? = null
    try {
        val bitmap = contentResolver.openInputStream(uri)?.use { input ->
            BitmapFactory.decodeStream(input, null, options)
        } ?: throw IllegalArgumentException("Unable to decode camera image")
        decoded = bitmap
        val orientedWidth = if (swapDimensions) bitmap.height else bitmap.width
        val orientedHeight = if (swapDimensions) bitmap.width else bitmap.height
        val matrix = cameraOrientationMatrix(orientation) ?: Matrix()
        matrix.postScale(targetWidth / orientedWidth.toFloat(), targetHeight / orientedHeight.toFloat())
        val result = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        transformed = result
        if (result !== bitmap) {
            bitmap.recycle()
            decoded = null
        }

        val output = ByteArrayOutputStream()
        check(result.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)) {
            "Unable to compress camera image"
        }
        contentResolver.openOutputStream(uri, "wt")?.use { outputStream ->
            output.writeTo(outputStream)
        } ?: throw IllegalArgumentException("Unable to write camera image")
    } finally {
        if (transformed !== decoded) transformed?.recycle()
        decoded?.recycle()
    }
}

internal fun cameraTargetDimensions(width: Int, height: Int, maxDimension: Int, swapDimensions: Boolean): Pair<Int, Int> {
    require(width > 0 && height > 0 && maxDimension > 0)
    val orientedWidth = if (swapDimensions) height else width
    val orientedHeight = if (swapDimensions) width else height
    val scale = min(1f, maxDimension / max(orientedWidth, orientedHeight).toFloat())
    return (orientedWidth * scale).roundToInt().coerceAtLeast(1) to
        (orientedHeight * scale).roundToInt().coerceAtLeast(1)
}

internal fun cameraSampleSize(width: Int, height: Int, maxDimension: Int): Int {
    require(width > 0 && height > 0 && maxDimension > 0)
    val longestSide = max(width, height)
    var sampleSize = 1
    // Decode near the target size to bound memory while limiting upscaling to about 1.33x.
    while (longestSide / sampleSize > maxDimension * 3 / 2) sampleSize *= 2
    return sampleSize
}

private fun cameraOrientationMatrix(orientation: Int): Matrix? = when (orientation) {
    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> Matrix().apply { setScale(-1f, 1f) }
    ExifInterface.ORIENTATION_ROTATE_180 -> Matrix().apply { setRotate(180f) }
    ExifInterface.ORIENTATION_FLIP_VERTICAL -> Matrix().apply {
        setRotate(180f)
        postScale(-1f, 1f)
    }
    ExifInterface.ORIENTATION_TRANSPOSE -> Matrix().apply {
        setRotate(90f)
        postScale(-1f, 1f)
    }
    ExifInterface.ORIENTATION_ROTATE_90 -> Matrix().apply { setRotate(90f) }
    ExifInterface.ORIENTATION_TRANSVERSE -> Matrix().apply {
        setRotate(-90f)
        postScale(-1f, 1f)
    }
    ExifInterface.ORIENTATION_ROTATE_270 -> Matrix().apply { setRotate(-90f) }
    else -> null
}
