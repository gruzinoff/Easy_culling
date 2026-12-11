package app.easyculling.edit

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.MediaScannerConnection
import androidx.exifinterface.media.ExifInterface
import app.easyculling.data.AppLog
import app.easyculling.data.Photo
import app.easyculling.meta.JpegXmp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** A magic-wand mask covering the whole source at a lower resolution (w × h). */
class WandMask(val bytes: ByteArray, val w: Int, val h: Int)

object EditRenderer {

    /** Source pixels → output pixels (rotation by 90s, straighten, crop). No scaling. */
    fun sourceToOutput(c: Crop, sw: Int, sh: Int, includeCrop: Boolean = true): Matrix {
        val m = Matrix()
        when (((c.rotation % 360) + 360) % 360) {
            90 -> { m.postRotate(90f); m.postTranslate(sh.toFloat(), 0f) }
            180 -> { m.postRotate(180f); m.postTranslate(sw.toFloat(), sh.toFloat()) }
            270 -> { m.postRotate(270f); m.postTranslate(0f, sw.toFloat()) }
        }
        val (fw, fh) = CropGeom.frameSize(sw, sh, c.rotation)
        m.postRotate(c.straighten, fw / 2f, fh / 2f)
        if (includeCrop) m.postTranslate(-c.left * fw, -c.top * fh)
        return m
    }

    /** Full size of an image as displayed (after EXIF rotation), and its EXIF orientation. */
    fun sourceInfo(path: String): Triple<Int, Int, Int> {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, o)
        val orientation = runCatching {
            ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        var w = o.outWidth; var h = o.outHeight
        if (w <= 0 || h <= 0) {
            // e.g. DNG: ask ImageDecoder.
            var size = 0 to 0
            runCatching {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(File(path))) { d, info, _ ->
                    size = info.size.width to info.size.height; d.setTargetSampleSize(64)
                }.recycle()
            }
            return Triple(size.first, size.second, ExifInterface.ORIENTATION_NORMAL)
        }
        if (orientation == ExifInterface.ORIENTATION_ROTATE_90 || orientation == ExifInterface.ORIENTATION_ROTATE_270) {
            val t = w; w = h; h = t
        }
        return Triple(w, h, orientation)
    }

    /** Upright copy of the photo with its long side ≤ [maxSide], as a mutable software bitmap. */
    fun decodePreview(path: String, maxSide: Int): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(File(path))) { d, info, _ ->
            val long = max(info.size.width, info.size.height)
            if (long > maxSide) {
                val s = maxSide.toFloat() / long
                d.setTargetSize((info.size.width * s).toInt().coerceAtLeast(1), (info.size.height * s).toInt().coerceAtLeast(1))
            }
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.isMutableRequired = true
        }

    /**
     * Decodes the upright source rectangle [r] at 1/[sample] resolution (JPEG only), or null.
     * Handles EXIF orientation (BitmapRegionDecoder works on the stored, unrotated pixels).
     */
    fun decodeRegion(path: String, r: Rect, sample: Int, orientation: Int, uprightW: Int, uprightH: Int): Bitmap? = runCatching {
        val dec = BitmapRegionDecoder.newInstance(path) ?: return null
        try {
            val rw = dec.width; val rh = dec.height
            val raw = when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> Rect(r.top, rh - r.right, r.bottom, rh - r.left)
                ExifInterface.ORIENTATION_ROTATE_270 -> Rect(rw - r.bottom, r.left, rw - r.top, r.right)
                ExifInterface.ORIENTATION_ROTATE_180 -> Rect(rw - r.right, rh - r.bottom, rw - r.left, rh - r.top)
                else -> Rect(r)
            }
            if (!raw.intersect(0, 0, rw, rh)) return null
            val bmp = dec.decodeRegion(raw, BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inMutable = true
            }) ?: return null
            val deg = when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                else -> 0f
            }
            if (deg == 0f) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg) }, true)
                .copy(Bitmap.Config.ARGB_8888, true).also { bmp.recycle() }
        } finally {
            dec.recycle()
        }
    }.onFailure { AppLog.e("Region decode failed", it) }.getOrNull()

    /**
     * The combined mask of [layer] for a target of w × h pixels showing the source from (ox, oy)
     * at [scale] target pixels per source pixel. [wand] covers the whole source (sw × sh).
     */
    fun layerMask(layer: Layer, w: Int, h: Int, ox: Float, oy: Float, scale: Float, sw: Int, wand: WandMask?): ByteArray {
        val m = ByteArray(w * h)
        if (wand != null && layer.wandPoints.isNotEmpty()) {
            val k = wand.w.toFloat() / sw // wand px per source px
            Masks.scaleInto(wand.bytes, wand.w, wand.h, m, w, h, ox * k, oy * k, k / scale)
        }
        Masks.drawStrokes(m, w, h, layer.strokes, ox, oy, scale)
        if (layer.invert) Masks.invert(m)
        return m
    }

    /** Applies the global and local adjustments to [bmp] (which shows the source from ox/oy at [scale]). */
    suspend fun process(
        bmp: Bitmap, state: EditState, ox: Float, oy: Float, scale: Float, sw: Int,
        wand: (Layer) -> WandMask?,
        masksOverride: Map<Int, ByteArray> = emptyMap(),
    ) = withContext(Dispatchers.Default) {
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val active = state.layers.filter { !it.adjust.isIdentity && (it.strokes.isNotEmpty() || it.wandPoints.isNotEmpty() || it.invert) }
        val layers = active.map { l ->
            Pipeline.Prepared(l.adjust) to (masksOverride[l.id] ?: layerMask(l, w, h, ox, oy, scale, sw, wand(l)))
        }
        parallelRows(h) { a, b -> Pipeline.process(px, w, a, b, Pipeline.Prepared(state.global), layers) }
        bmp.setPixels(px, 0, w, 0, 0, w, h)
    }

    private suspend fun parallelRows(h: Int, block: (Int, Int) -> Unit) = coroutineScope {
        val n = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
        val chunk = (h + n - 1) / n
        (0 until n).map { i ->
            async(Dispatchers.Default) {
                val a = i * chunk; val b = min(h, a + chunk)
                if (a < b) block(a, b)
            }
        }.awaitAll()
    }

    // ---- saving ----

    private val EXIF_TAGS = listOf(
        ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_LENS_MAKE, ExifInterface.TAG_LENS_MODEL,
        ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
        ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
        ExifInterface.TAG_EXPOSURE_PROGRAM, ExifInterface.TAG_METERING_MODE, ExifInterface.TAG_FLASH, ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP, ExifInterface.TAG_ARTIST, ExifInterface.TAG_COPYRIGHT,
    )

    /**
     * Renders the edit at full resolution and saves it as a new JPEG next to the original
     * ("name_edit.jpg", "name_edit_1.jpg"…). Ratings, labels and camera data are copied over.
     */
    suspend fun export(context: Context, photo: Photo, state: EditState, wand: (Layer) -> WandMask?): File = withContext(Dispatchers.IO) {
        val path = photo.path
        val src = ImageDecoder.decodeBitmap(ImageDecoder.createSource(File(path))) { d, _, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.isMutableRequired = true
        }
        val sw = src.width; val sh = src.height
        // Adjust in bands so full-resolution masks never need to exist all at once.
        val band = 256
        var y = 0
        val active = state.layers.filter { !it.adjust.isIdentity && (it.strokes.isNotEmpty() || it.wandPoints.isNotEmpty() || it.invert) }
        if (!state.global.isIdentity || active.isNotEmpty()) {
            val globalPrep = Pipeline.Prepared(state.global)
            val preps = active.map { Pipeline.Prepared(it.adjust) }
            val px = IntArray(sw * band)
            while (y < sh) {
                val bh = min(band, sh - y)
                src.getPixels(px, 0, sw, 0, y, sw, bh)
                val masks = active.map { l -> layerMask(l, sw, bh, 0f, y.toFloat(), 1f, sw, wand(l)) }
                parallelRows(bh) { a, b -> Pipeline.process(px, sw, a, b, globalPrep, preps.zip(masks)) }
                src.setPixels(px, 0, sw, 0, y, sw, bh)
                y += bh
            }
        }
        // Rotate / straighten / crop.
        val (ow, oh) = CropGeom.outputSize(state.crop, sw, sh)
        val out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        Canvas(out).apply {
            drawColor(android.graphics.Color.WHITE)
            drawBitmap(src, sourceToOutput(state.crop, sw, sh), Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        }
        src.recycle()

        val orig = File(path)
        val dir = orig.parentFile ?: throw IllegalStateException("No folder")
        val base = orig.nameWithoutExtension
        var file = File(dir, "${base}_edit.jpg")
        var n = 1
        while (file.exists()) { file = File(dir, "${base}_edit_$n.jpg"); n++ }
        FileOutputStream(file).use { out.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        out.recycle()

        // Camera data from the original (the pixels are already upright: orientation = normal).
        runCatching {
            val from = ExifInterface(path)
            val to = ExifInterface(file)
            EXIF_TAGS.forEach { t -> from.getAttribute(t)?.let { to.setAttribute(t, it) } }
            to.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            to.setAttribute(ExifInterface.TAG_SOFTWARE, "Easy Culling")
            to.saveAttributes()
        }.onFailure { AppLog.e("EXIF copy failed for ${file.name}", it) }
        // Rating, colour label and labels, inside the new file.
        runCatching { JpegXmp.write(file, photo.rating, photo.label, photo.tags) }
            .onFailure { AppLog.e("Metadata write failed for ${file.name}", it) }
        MediaScannerConnection.scanFile(context, arrayOf(file.path), arrayOf("image/jpeg"), null)
        AppLog.i("Edit saved: ${file.path} (${ow}x$oh)")
        file
    }

    /** Bounding box (in source pixels) of a quad given in output coordinates. */
    fun outputRectToSource(rect: RectF, toOutput: Matrix, sw: Int, sh: Int): Rect? {
        val inv = Matrix()
        if (!toOutput.invert(inv)) return null
        val pts = floatArrayOf(rect.left, rect.top, rect.right, rect.top, rect.left, rect.bottom, rect.right, rect.bottom)
        inv.mapPoints(pts)
        val xs = listOf(pts[0], pts[2], pts[4], pts[6]); val ys = listOf(pts[1], pts[3], pts[5], pts[7])
        val r = Rect(
            floor(xs.min()).toInt() - 2, floor(ys.min()).toInt() - 2,
            kotlin.math.ceil(xs.max()).toInt() + 2, kotlin.math.ceil(ys.max()).toInt() + 2,
        )
        return if (r.intersect(0, 0, sw, sh)) r else null
    }
}
