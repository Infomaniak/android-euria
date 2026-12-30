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
    if (width <= 0 || height <= 0) throw IllegalArgumentException("Invalid camera image bounds")
    if (max(width, height) <= MAX_CAMERA_DIMENSION) return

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

    var sampled: Bitmap? = null
    var oriented: Bitmap? = null
    var scaled: Bitmap? = null
    try {
        val decoded = contentResolver.openInputStream(uri)?.use { input ->
            BitmapFactory.decodeStream(input, null, options)
        } ?: throw IllegalArgumentException("Unable to decode camera image")
        sampled = decoded
        val orientedBitmap = cameraOrientationMatrix(orientation)?.let { matrix ->
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        } ?: decoded
        oriented = orientedBitmap
        val scaledBitmap = if (orientedBitmap.width == targetWidth && orientedBitmap.height == targetHeight) {
            orientedBitmap
        } else {
            Bitmap.createScaledBitmap(orientedBitmap, targetWidth, targetHeight, true)
        }
        scaled = scaledBitmap

        val output = ByteArrayOutputStream()
        check(scaledBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)) {
            "Unable to compress camera image"
        }
        contentResolver.openOutputStream(uri, "wt")?.use { outputStream ->
            outputStream.write(output.toByteArray())
        } ?: throw IllegalArgumentException("Unable to write camera image")
    } finally {
        if (scaled !== oriented) scaled?.recycle()
        if (oriented !== sampled) oriented?.recycle()
        sampled?.recycle()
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
    var sampleSize = 1
    while (max(width, height) / (sampleSize * 2) >= maxDimension) sampleSize *= 2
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
