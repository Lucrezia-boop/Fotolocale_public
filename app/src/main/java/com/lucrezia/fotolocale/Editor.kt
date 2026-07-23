package com.lucrezia.fotolocale

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import coil.imageLoader
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil

enum class FilterType(val label: String) {
    NONE("None"), MONO("Mono"), SEPIA("Sepia"), VIVID("Vivid"),
    WARM("Warm"), COOL("Cool"), FADE("Fade")
}

data class ColorParams(
    val brightness: Float = 0f,   // -100 .. 100
    val contrast: Float = 1f,     // 0.5 .. 1.6
    val saturation: Float = 1f,   // 0 .. 2
    val filter: FilterType = FilterType.NONE
)

private fun scaleMatrix(r: Float, g: Float, b: Float): ColorMatrix =
    ColorMatrix(floatArrayOf(
        r, 0f, 0f, 0f, 0f,
        0f, g, 0f, 0f, 0f,
        0f, 0f, b, 0f, 0f,
        0f, 0f, 0f, 1f, 0f
    ))

private fun contrastMatrix(s: Float, extraOffset: Float): ColorMatrix {
    val off = 128f * (1f - s) + extraOffset
    return ColorMatrix(floatArrayOf(
        s, 0f, 0f, 0f, off,
        0f, s, 0f, 0f, off,
        0f, 0f, s, 0f, off,
        0f, 0f, 0f, 1f, 0f
    ))
}

private fun filterMatrix(f: FilterType): ColorMatrix? = when (f) {
    FilterType.NONE -> null
    FilterType.MONO -> ColorMatrix().apply { setSaturation(0f) }
    FilterType.SEPIA -> ColorMatrix().apply {
        setSaturation(0f)
        postConcat(ColorMatrix(floatArrayOf(
            1.10f, 0f, 0f, 0f, 18f,
            0f, 1.00f, 0f, 0f, 6f,
            0f, 0f, 0.82f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f
        )))
    }
    FilterType.VIVID -> ColorMatrix().apply {
        setSaturation(1.35f)
        postConcat(contrastMatrix(1.08f, 0f))
    }
    FilterType.WARM -> scaleMatrix(1.08f, 1.02f, 0.90f)
    FilterType.COOL -> scaleMatrix(0.92f, 1.00f, 1.10f)
    FilterType.FADE -> contrastMatrix(0.85f, 16f)
}

fun buildColorMatrix(p: ColorParams): ColorMatrix {
    val cm = filterMatrix(p.filter) ?: ColorMatrix()
    if (p.saturation != 1f) {
        cm.postConcat(ColorMatrix().apply { setSaturation(p.saturation) })
    }
    if (p.contrast != 1f || p.brightness != 0f) {
        cm.postConcat(contrastMatrix(p.contrast, p.brightness))
    }
    return cm
}

// ------------------------------------------------------------ edit ops

sealed class EditOp {
    data object Rotate90 : EditOp()
    data class Crop(val l: Float, val t: Float, val r: Float, val b: Float) : EditOp()
}

fun rotate90(src: Bitmap): Bitmap {
    val m = Matrix()
    m.postRotate(90f)
    return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
}

fun cropNormalized(src: Bitmap, rect: List<Float>): Bitmap {
    val x = (rect[0] * src.width).toInt().coerceIn(0, src.width - 2)
    val y = (rect[1] * src.height).toInt().coerceIn(0, src.height - 2)
    val w = ((rect[2] - rect[0]) * src.width).toInt().coerceIn(1, src.width - x)
    val h = ((rect[3] - rect[1]) * src.height).toInt().coerceIn(1, src.height - y)
    return Bitmap.createBitmap(src, x, y, w, h)
}

fun applyOps(src: Bitmap, ops: List<EditOp>): Bitmap {
    var bmp = src
    ops.forEach { op ->
        bmp = when (op) {
            is EditOp.Rotate90 -> rotate90(bmp)
            is EditOp.Crop -> cropNormalized(bmp, listOf(op.l, op.t, op.r, op.b))
        }
    }
    return bmp
}

fun applyColor(src: Bitmap, p: ColorParams): Bitmap {
    if (p == ColorParams()) return src
    val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    paint.colorFilter = ColorMatrixColorFilter(buildColorMatrix(p))
    Canvas(out).drawBitmap(src, 0f, 0f, paint)
    return out
}

// ------------------------------------------------------------ markup

/** A point on the image in normalized coordinates: 0..1, origin top-left. */
data class Pt(val x: Float, val y: Float)

/**
 * One finger stroke.
 *
 * Coordinates are normalized to the image, so a stroke drawn on the
 * downscaled preview lands in exactly the same place on the full resolution
 * save. [widthFrac] is a fraction of the image's shorter side for the same
 * reason: the pen keeps its relative thickness whatever the output size is.
 */
data class MarkStroke(
    val color: Int,
    val widthFrac: Float,
    val pts: List<Pt>
)

/** The same stroke after the image under it is rotated 90 degrees clockwise. */
fun MarkStroke.rotated90(): MarkStroke = copy(pts = pts.map { Pt(1f - it.y, it.x) })

/**
 * The same stroke after the image under it is cropped to [rect]. Points
 * outside the new frame keep their out-of-range coordinates instead of being
 * clamped: the canvas clips them, so a line running off the edge stays
 * straight rather than bending back along the border. [widthScale] is the old
 * shorter side over the new one, which preserves the pen's absolute thickness
 * across a crop.
 */
fun MarkStroke.cropped(rect: List<Float>, widthScale: Float): MarkStroke {
    val w = (rect[2] - rect[0]).coerceAtLeast(1e-4f)
    val h = (rect[3] - rect[1]).coerceAtLeast(1e-4f)
    return copy(
        widthFrac = widthFrac * widthScale,
        pts = pts.map { Pt((it.x - rect[0]) / w, (it.y - rect[1]) / h) }
    )
}

/**
 * Builds the smoothed outline of a stroke into any path-like receiver.
 *
 * Raw finger samples are polylines and look faceted. Each sample becomes the
 * control point of a quadratic curve running between the midpoints of its
 * neighbors, which is the standard way to turn touch input into a continuous
 * line: the curve passes through every midpoint and bends towards every
 * sample, so corners round off without the line drifting off the finger.
 */
private fun buildStrokePath(pts: List<Pt>, path: Path, w: Float, h: Float) {
    if (pts.size < 2) return
    path.moveTo(pts[0].x * w, pts[0].y * h)
    if (pts.size == 2) {
        path.lineTo(pts[1].x * w, pts[1].y * h)
        return
    }
    for (i in 1 until pts.size - 1) {
        path.quadTo(
            pts[i].x * w, pts[i].y * h,
            (pts[i].x + pts[i + 1].x) / 2f * w, (pts[i].y + pts[i + 1].y) / 2f * h
        )
    }
    path.lineTo(pts[pts.size - 1].x * w, pts[pts.size - 1].y * h)
}

/**
 * Paints strokes onto a plain Android canvas of size [w] x [h].
 *
 * The live preview and the saved file both come through here, so what the
 * finger draws on screen is the same geometry that lands in the pixels; there
 * is no second implementation to drift out of sync.
 */
fun paintStrokes(canvas: Canvas, strokes: List<MarkStroke>, w: Float, h: Float) {
    if (strokes.isEmpty() || w <= 0f || h <= 0f) return
    val minSide = minOf(w, h)
    val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    val path = Path()
    strokes.forEach { s ->
        if (s.pts.isEmpty()) return@forEach
        val width = (s.widthFrac * minSide).coerceAtLeast(1f)
        if (s.pts.size == 1) {
            dot.color = s.color
            canvas.drawCircle(s.pts[0].x * w, s.pts[0].y * h, width / 2f, dot)
        } else {
            pen.color = s.color
            pen.strokeWidth = width
            path.reset()
            buildStrokePath(s.pts, path, w, h)
            canvas.drawPath(path, pen)
        }
    }
}

/**
 * Burns strokes into a bitmap. Decoded bitmaps are immutable, so this copies
 * before painting unless the caller already owns a mutable one.
 */
fun drawStrokes(src: Bitmap, strokes: List<MarkStroke>): Bitmap {
    if (strokes.isEmpty()) return src
    val out = if (src.isMutable) src else src.copy(Bitmap.Config.ARGB_8888, true) ?: return src
    paintStrokes(Canvas(out), strokes, out.width.toFloat(), out.height.toFloat())
    return out
}

// ------------------------------------------------------------ decode

private fun decode(context: Context, uri: Uri, maxDim: Int): Bitmap {
    val source = ImageDecoder.createSource(context.contentResolver, uri)
    return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val maxSide = maxOf(info.size.width, info.size.height)
        if (maxDim in 1 until maxSide) {
            decoder.setTargetSampleSize(ceil(maxSide / maxDim.toDouble()).toInt())
        }
    }
}

suspend fun loadBitmap(context: Context, uri: Uri, maxDim: Int): Bitmap? =
    withContext(Dispatchers.IO) {
        try {
            decode(context, uri, maxDim)
        } catch (e: Exception) {
            null
        }
    }

/** Full resolution if memory allows, otherwise capped at 4096 px. */
suspend fun loadBitmapFull(context: Context, uri: Uri): Bitmap? =
    withContext(Dispatchers.IO) {
        try {
            decode(context, uri, 0)
        } catch (oom: OutOfMemoryError) {
            try { decode(context, uri, 4096) } catch (e: Throwable) { null }
        } catch (e: Exception) {
            null
        }
    }

// ------------------------------------------------------------ save

fun saveAsCopy(context: Context, bmp: Bitmap, sourceName: String): Boolean {
    return try {
        val base = sourceName.substringBeforeLast('.').ifBlank { "IMG" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "${base}_edit_$stamp.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Fotolocale")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
        ) ?: return false
        val ok = context.contentResolver.openOutputStream(uri)?.use {
            bmp.compress(Bitmap.CompressFormat.JPEG, 95, it)
        } ?: false
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        context.contentResolver.update(uri, values, null, null)
        ok
    } catch (e: Exception) {
        false
    }
}

/**
 * Coil caches decoded images by uri string. An overwrite changes the bytes
 * behind the same uri, so without eviction the app keeps showing the pre-edit
 * image from cache and the edit looks lost. Call after any in-place write.
 */
fun evictImageCaches(context: Context, uri: Uri) {
    try {
        val loader = context.imageLoader
        loader.memoryCache?.clear()
        loader.diskCache?.remove(uri.toString())
    } catch (e: Exception) {
        // eviction is best-effort; a cold reload also picks up the new bytes
    }
}

/**
 * Deletes a file that arrived through "Open with" from a provider that is not
 * MediaStore. Those uris cannot go into MediaStore.createDeleteRequest, so
 * there is no system confirmation dialog and no recovery path: a documents
 * provider is asked through DocumentsContract, anything else through a plain
 * resolver delete.
 *
 * Returns false when the sending app granted read-only access, which is the
 * common case for a plain ACTION_VIEW. The caller must report that rather
 * than assume the file went away.
 */
fun deleteForeignUri(context: Context, uri: Uri): Boolean = try {
    if (DocumentsContract.isDocumentUri(context, uri)) {
        DocumentsContract.deleteDocument(context.contentResolver, uri)
    } else {
        context.contentResolver.delete(uri, null, null) > 0
    }
} catch (e: Exception) {
    false
}

/** Must only be called after MediaStore.createWriteRequest was granted. */
fun overwrite(context: Context, uri: Uri, bmp: Bitmap, mime: String): Boolean {
    val fmt = if (mime.contains("png")) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
    val resolver = context.contentResolver
    // "rwt" through a file descriptor truncates reliably; some providers
    // ignore or reject the plain "wt" stream mode, leaving the original file
    // untouched or with trailing bytes of the old image.
    val ok = try {
        resolver.openFileDescriptor(uri, "rwt")?.use { pfd ->
            FileOutputStream(pfd.fileDescriptor).use { out ->
                val done = bmp.compress(fmt, 95, out)
                out.flush()
                done
            }
        } ?: false
    } catch (e: Exception) {
        try {
            resolver.openOutputStream(uri, "wt")?.use { bmp.compress(fmt, 95, it) } ?: false
        } catch (e2: Exception) {
            false
        }
    }
    if (ok) evictImageCaches(context, uri)
    return ok
}
