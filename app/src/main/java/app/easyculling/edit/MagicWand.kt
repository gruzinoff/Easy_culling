package app.easyculling.edit

import android.content.Context
import android.graphics.Bitmap
import app.easyculling.data.AppLog
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.components.containers.NormalizedKeypoint
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.interactivesegmenter.InteractiveSegmenter
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * "Tap an object → mask", fully on the phone (Google MediaPipe interactive segmenter with the
 * magic_touch model, bundled in the app). Masks are computed on the preview copy and cached.
 */
object MagicWand {
    private const val MODEL = "magic_touch.tflite"
    @Volatile private var segmenter: InteractiveSegmenter? = null
    private val cache = ConcurrentHashMap<String, ByteArray>()

    private fun engine(context: Context): InteractiveSegmenter? {
        segmenter?.let { return it }
        return synchronized(this) {
            segmenter ?: runCatching {
                val options = InteractiveSegmenter.InteractiveSegmenterOptions.builder()
                    .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).build())
                    .setOutputCategoryMask(true)
                    .setOutputConfidenceMasks(false)
                    .build()
                InteractiveSegmenter.createFromOptions(context.applicationContext, options)
            }.onFailure { AppLog.e("Magic wand unavailable", it) }.getOrNull().also { segmenter = it }
        }
    }

    /** Mask (preview size) of the object at source point (x, y), or null. */
    private fun single(context: Context, preview: Bitmap, path: String, x: Float, y: Float, sw: Int, sh: Int): ByteArray? {
        val nx = (x / sw).coerceIn(0f, 1f)
        val ny = (y / sh).coerceIn(0f, 1f)
        val key = "$path:${preview.width}x${preview.height}:${"%.4f".format(nx)},${"%.4f".format(ny)}"
        cache[key]?.let { return it }
        val seg = engine(context) ?: return null
        val w = preview.width; val h = preview.height
        val out = runCatching {
            val roi = InteractiveSegmenter.RegionOfInterest.create(NormalizedKeypoint.create(nx, ny))
            val result = synchronized(this) { seg.segment(BitmapImageBuilder(preview).build(), roi) }
            val mask = result.categoryMask().orElse(null) ?: return null
            val buf = ByteBufferExtractor.extract(mask)
            val mw = mask.width; val mh = mask.height
            val bytes = ByteArray(mw * mh)
            buf.rewind(); buf.get(bytes, 0, minOf(bytes.size, buf.remaining()))
            // The tapped pixel tells which category value means "the object".
            val tx = (nx * (mw - 1)).roundToInt(); val ty = (ny * (mh - 1)).roundToInt()
            val objectValue = bytes[ty * mw + tx]
            val sel = ByteArray(mw * mh) { i -> if (bytes[i] == objectValue) -1 else 0 }
            if (sel.all { it == (-1).toByte() }) return null // whole picture: nothing recognised
            if (mw == w && mh == h) sel else ByteArray(w * h).also { Masks.scaleInto(sel, mw, mh, it, w, h) }
        }.onFailure { AppLog.e("Magic wand failed", it) }.getOrNull() ?: return null
        cache[key] = out
        return out
    }

    /** Union of the objects at all of [points] (source pixels), as a mask over the whole source. */
    fun mask(context: Context, preview: Bitmap, path: String, points: List<Pair<Float, Float>>, sw: Int, sh: Int): WandMask? {
        val w = preview.width; val h = preview.height
        val union = ByteArray(w * h)
        var any = false
        for ((x, y) in points) {
            val m = single(context, preview, path, x, y, sw, sh) ?: continue
            any = true
            for (i in union.indices) if (m[i] != 0.toByte() && (m[i].toInt() and 0xFF) > (union[i].toInt() and 0xFF)) union[i] = m[i]
        }
        return if (any) WandMask(union, w, h) else null
    }
}
