package com.shawnrodis.toolbox.tools

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri

/**
 * Sampled image decoding (v1.3.22 patch): Square Pic and the PDF
 * Tools image preview used to full-decode whatever photo was picked
 * — a 50 MP shot (8160x6120) is ~200 MB of ARGB held in memory to
 * render a 2048x2048 export or a preview a few hundred dp tall.
 * These helpers decode at a power-of-two sample near the size that
 * is actually displayed/exported instead.
 */

/**
 * Power-of-two BitmapFactory sample size for a [srcW]x[srcH] image
 * that will be used at about [reqW]x[reqH]: the largest sample that
 * keeps BOTH decoded axes at or above the request (so neither the
 * fit axis nor the fill-and-crop axis drops under the output size),
 * raised further when needed so the decoded long axis never exceeds
 * [maxDim] (extreme-aspect images whose short axis alone would keep
 * them whole). Pure Kotlin so it is JVM-unit-testable.
 *
 * Examples: 8160x6120 for Square Pic's 2048 export samples by 2 to
 * 4080x3060 (~50 MB instead of ~200 MB); the same photo for a PDF
 * Tools preview (1024 request, 2048 cap) samples by 4 to 2040x1530.
 */
fun imageSampleSize(srcW: Int, srcH: Int, reqW: Int, reqH: Int, maxDim: Int): Int {
    if (srcW <= 0 || srcH <= 0 || reqW <= 0 || reqH <= 0 || maxDim <= 0) return 1
    var sample = 1
    while (
        (srcW / (sample * 2) >= reqW && srcH / (sample * 2) >= reqH) ||
        maxOf(srcW, srcH) / sample > maxDim
    ) {
        sample *= 2
    }
    return sample
}

/**
 * Decodes the image at [uri] sampled near [reqW]x[reqH] (see
 * [imageSampleSize]): a bounds-only first pass reads the dimensions
 * without allocating pixels, then the real decode uses the computed
 * sample size. Falls back to a plain full decode when the bounds
 * pass cannot read dimensions (a format BitmapFactory decodes but
 * does not describe), which is the pre-patch behaviour. Returns null
 * when the image cannot be decoded at all.
 */
fun decodeSampledBitmap(
    resolver: ContentResolver,
    uri: Uri,
    reqW: Int,
    reqH: Int,
    maxDim: Int
): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    try {
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    } catch (e: Exception) {
        // Fall through: the decode below reports failure as null.
    }
    val opts = BitmapFactory.Options().apply {
        inSampleSize = imageSampleSize(bounds.outWidth, bounds.outHeight, reqW, reqH, maxDim)
    }
    return resolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, opts)
    }
}
