package app.easyculling.edit

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** One adjustable property. Values are -1…1 in the UI; exposure maps to -2…+2 EV. */
enum class Param(val label: String) {
    EXPOSURE("Exposure"), CONTRAST("Contrast"), HIGHLIGHTS("Highlights"),
    SHADOWS("Shadows"), WARMTH("Warmth"), SATURATION("Saturation"),
}

/** A set of adjustment values, each -1…1 (0 = unchanged). */
data class Adjust(val values: Map<Param, Float> = emptyMap()) {
    operator fun get(p: Param): Float = values[p] ?: 0f
    fun with(p: Param, v: Float): Adjust = Adjust(values + (p to v.coerceIn(-1f, 1f)))
    val isIdentity: Boolean get() = values.values.all { abs(it) < 1e-4f }
}

/** A brush stroke in *source image* pixels. */
class Stroke(val points: FloatArray, val radius: Float, val erase: Boolean)

/** A local adjustment: a mask (brush strokes and/or magic-wand selections) plus its values. */
data class Layer(
    val id: Int,
    val adjust: Adjust = Adjust(mapOf(Param.EXPOSURE to 0.3f)),
    val strokes: List<Stroke> = emptyList(),
    /** Magic-wand taps in *source* pixels. */
    val wandPoints: List<Pair<Float, Float>> = emptyList(),
    val invert: Boolean = false,
)

enum class Ratio(val label: String, val w: Float, val h: Float) {
    ORIGINAL("Original", 0f, 0f), FREE("Free", 0f, 0f),
    R3_4("3:4", 3f, 4f), R9_16("9:16", 9f, 16f), R1_1("1:1", 1f, 1f), R2_3("2:3", 2f, 3f),
}

/**
 * Crop & rotation. [rotation] is a multiple of 90; [straighten] in degrees (-45…45).
 * The crop rectangle is normalized (0…1) within the "frame" = the source rotated by [rotation]
 * (width/height swapped for 90/270). Straightening rotates the content about the frame centre.
 */
data class Crop(
    val rotation: Int = 0,
    val straighten: Float = 0f,
    val left: Float = 0f, val top: Float = 0f, val right: Float = 1f, val bottom: Float = 1f,
    val ratio: Ratio = Ratio.ORIGINAL,
    val flipped: Boolean = false,
) {
    val isIdentity: Boolean get() =
        rotation % 360 == 0 && abs(straighten) < 0.01f && left <= 0f && top <= 0f && right >= 1f && bottom >= 1f
}

data class EditState(
    val crop: Crop = Crop(),
    val global: Adjust = Adjust(),
    val layers: List<Layer> = emptyList(),
) {
    val isIdentity: Boolean get() = crop.isIdentity && global.isIdentity && layers.all { it.adjust.isIdentity || (it.strokes.isEmpty() && it.wandPoints.isEmpty()) }
}

// -------------------------------------------------------------------------------------------
// Pixel pipeline
// -------------------------------------------------------------------------------------------

object Pipeline {
    private const val WEIGHT_R = 0.299f
    private const val WEIGHT_G = 0.587f
    private const val WEIGHT_B = 0.114f

    /** Prepared constants of an [Adjust] so the per-pixel loop stays cheap. */
    class Prepared(a: Adjust) {
        val exposureGain = 2f.pow(a[Param.EXPOSURE] * 2f / 2.2f) // ±2 EV in gamma space
        val contrast = 1f + a[Param.CONTRAST] * 0.6f
        val highlights = a[Param.HIGHLIGHTS] * 0.45f
        val shadows = a[Param.SHADOWS] * 0.45f
        val warmth = a[Param.WARMTH] * 0.12f
        val saturation = 1f + a[Param.SATURATION]
        val identity = a.isIdentity
    }

    /** Applies [p] to one colour (components 0…1) in place in [c]. */
    fun apply(p: Prepared, c: FloatArray) {
        if (p.identity) return
        var r = c[0] * p.exposureGain
        var g = c[1] * p.exposureGain
        var b = c[2] * p.exposureGain
        // Shadows / highlights act on brightness, keeping the hue.
        if (p.shadows != 0f || p.highlights != 0f) {
            val l = (WEIGHT_R * r + WEIGHT_G * g + WEIGHT_B * b).coerceIn(0f, 1.5f)
            val dl = l.coerceAtMost(1f)
            val ws = (1f - dl).let { it * it * it }
            val wh = dl * dl * dl
            val delta = p.shadows * ws * 0.9f + p.highlights * wh * 0.9f
            if (l > 0.02f) {
                val f = ((l + delta) / l).coerceAtLeast(0f)
                r *= f; g *= f; b *= f
            } else {
                r += delta; g += delta; b += delta
            }
        }
        if (p.contrast != 1f) {
            r = (r - 0.5f) * p.contrast + 0.5f
            g = (g - 0.5f) * p.contrast + 0.5f
            b = (b - 0.5f) * p.contrast + 0.5f
        }
        if (p.warmth != 0f) {
            r *= 1f + p.warmth
            g *= 1f + p.warmth * 0.2f
            b *= 1f - p.warmth
        }
        if (p.saturation != 1f) {
            val l = WEIGHT_R * r + WEIGHT_G * g + WEIGHT_B * b
            r = l + (r - l) * p.saturation
            g = l + (g - l) * p.saturation
            b = l + (b - l) * p.saturation
        }
        c[0] = r.coerceIn(0f, 1f); c[1] = g.coerceIn(0f, 1f); c[2] = b.coerceIn(0f, 1f)
    }

    /**
     * Processes ARGB pixels [px] (row length [w]) for rows [y0, y1): global adjustment, then
     * every local layer blended by its mask (same size and layout as [px], 0…255).
     */
    fun process(
        px: IntArray, w: Int, y0: Int, y1: Int,
        global: Prepared, layers: List<Pair<Prepared, ByteArray>>,
    ) {
        val c = FloatArray(3)
        val d = FloatArray(3)
        for (y in y0 until y1) {
            var i = y * w
            val end = i + w
            while (i < end) {
                val argb = px[i]
                c[0] = ((argb shr 16) and 0xFF) / 255f
                c[1] = ((argb shr 8) and 0xFF) / 255f
                c[2] = (argb and 0xFF) / 255f
                apply(global, c)
                for ((prep, mask) in layers) {
                    val m = mask[i].toInt() and 0xFF
                    if (m == 0) continue
                    d[0] = c[0]; d[1] = c[1]; d[2] = c[2]
                    apply(prep, d)
                    val t = m / 255f
                    c[0] += (d[0] - c[0]) * t
                    c[1] += (d[1] - c[1]) * t
                    c[2] += (d[2] - c[2]) * t
                }
                px[i] = (argb and -0x1000000) or
                    ((c[0] * 255f + 0.5f).toInt() shl 16) or
                    ((c[1] * 255f + 0.5f).toInt() shl 8) or
                    (c[2] * 255f + 0.5f).toInt()
                i++
            }
        }
    }
}

// -------------------------------------------------------------------------------------------
// Masks
// -------------------------------------------------------------------------------------------

object Masks {
    /**
     * Draws a layer's strokes into [mask] (w × h) covering the source rectangle starting at
     * ([ox], [oy]) with [scale] mask pixels per source pixel. Painting is "max" (repainting doesn't
     * add up); erasing lowers the mask. A brush smaller than one mask pixel still sets the pixel
     * under it, so single pixels can be painted at high zoom.
     */
    fun drawStrokes(mask: ByteArray, w: Int, h: Int, strokes: List<Stroke>, ox: Float, oy: Float, scale: Float) {
        for (s in strokes) {
            val r = s.radius * scale
            val pts = s.points
            if (pts.size < 2) continue
            var px = (pts[0] - ox) * scale
            var py = (pts[1] - oy) * scale
            stamp(mask, w, h, px, py, r, s.erase)
            var k = 2
            while (k + 1 < pts.size) {
                val nx = (pts[k] - ox) * scale
                val ny = (pts[k + 1] - oy) * scale
                val dist = hypot(nx - px, ny - py)
                val step = max(0.5f, r * 0.25f)
                val n = ceil(dist / step).toInt().coerceAtLeast(1)
                for (j in 1..n) {
                    val t = j.toFloat() / n
                    stamp(mask, w, h, px + (nx - px) * t, py + (ny - py) * t, r, s.erase)
                }
                px = nx; py = ny
                k += 2
            }
        }
    }

    /** One round dab with a soft edge (full strength inside 60% of the radius). */
    fun stamp(mask: ByteArray, w: Int, h: Int, cx: Float, cy: Float, r: Float, erase: Boolean) {
        if (r < 0.75f) {
            val x = floor(cx).toInt(); val y = floor(cy).toInt()
            if (x in 0 until w && y in 0 until h) set(mask, y * w + x, 255, erase)
            return
        }
        val x0 = max(0, floor(cx - r).toInt()); val x1 = min(w - 1, ceil(cx + r).toInt())
        val y0 = max(0, floor(cy - r).toInt()); val y1 = min(h - 1, ceil(cy + r).toInt())
        val inner = r * 0.6f
        for (y in y0..y1) {
            val dy = y + 0.5f - cy
            for (x in x0..x1) {
                val dx = x + 0.5f - cx
                val dd = sqrt(dx * dx + dy * dy)
                if (dd > r) continue
                val a = if (dd <= inner) 255 else (255f * (r - dd) / (r - inner)).roundToInt()
                set(mask, y * w + x, a, erase)
            }
        }
    }

    private fun set(mask: ByteArray, i: Int, a: Int, erase: Boolean) {
        val cur = mask[i].toInt() and 0xFF
        val v = if (erase) min(cur, 255 - a) else max(cur, a)
        mask[i] = v.toByte()
    }

    fun invert(mask: ByteArray) {
        for (i in mask.indices) mask[i] = (255 - (mask[i].toInt() and 0xFF)).toByte()
    }

    /** Copies a (lower-resolution) mask into [dst], scaling with bilinear filtering. */
    fun scaleInto(src: ByteArray, sw: Int, sh: Int, dst: ByteArray, dw: Int, dh: Int, ox: Float = 0f, oy: Float = 0f, scale: Float = sw.toFloat() / dw) {
        for (y in 0 until dh) {
            val sy = ((y + 0.5f) * scale + oy - 0.5f).coerceIn(0f, sh - 1f)
            val y0 = floor(sy).toInt(); val y1 = min(sh - 1, y0 + 1); val fy = sy - y0
            for (x in 0 until dw) {
                val sx = ((x + 0.5f) * scale + ox - 0.5f).coerceIn(0f, sw - 1f)
                val x0 = floor(sx).toInt(); val x1 = min(sw - 1, x0 + 1); val fx = sx - x0
                val a = (src[y0 * sw + x0].toInt() and 0xFF) * (1 - fx) + (src[y0 * sw + x1].toInt() and 0xFF) * fx
                val b = (src[y1 * sw + x0].toInt() and 0xFF) * (1 - fx) + (src[y1 * sw + x1].toInt() and 0xFF) * fx
                dst[y * dw + x] = (a * (1 - fy) + b * fy).roundToInt().toByte()
            }
        }
    }
}

// -------------------------------------------------------------------------------------------
// Crop geometry
// -------------------------------------------------------------------------------------------

object CropGeom {
    /** Size of the frame (source rotated by a multiple of 90°). */
    fun frameSize(sw: Int, sh: Int, rotation: Int): Pair<Int, Int> =
        if ((rotation / 90) % 2 != 0) sh to sw else sw to sh

    /** Aspect (w/h) a ratio preset asks for in a frame, or null for free. */
    fun aspect(c: Crop, fw: Int, fh: Int): Float? = when (c.ratio) {
        Ratio.FREE -> null
        Ratio.ORIGINAL -> (fw.toFloat() / fh).let { if (c.flipped) 1f / it else it }
        else -> (c.ratio.w / c.ratio.h).let { if (c.flipped) 1f / it else it }
    }

    /** Is the frame point (x, y) inside the source content after straightening by [deg]? */
    fun insideContent(x: Float, y: Float, fw: Int, fh: Int, deg: Float): Boolean {
        val a = Math.toRadians(-deg.toDouble())
        val cx = fw / 2f; val cy = fh / 2f
        val dx = x - cx; val dy = y - cy
        val rx = (dx * cos(a) - dy * sin(a)).toFloat() + cx
        val ry = (dx * sin(a) + dy * cos(a)).toFloat() + cy
        val eps = 0.01f
        return rx >= -eps && ry >= -eps && rx <= fw + eps && ry <= fh + eps
    }

    private fun cornersInside(c: Crop, fw: Int, fh: Int): Boolean {
        val l = c.left * fw; val t = c.top * fh; val r = c.right * fw; val b = c.bottom * fh
        return insideContent(l, t, fw, fh, c.straighten) && insideContent(r, t, fw, fh, c.straighten) &&
            insideContent(l, b, fw, fh, c.straighten) && insideContent(r, b, fw, fh, c.straighten)
    }

    /** Shrinks the crop around its centre until it lies inside the (straightened) content. */
    fun fitInside(c: Crop, fw: Int, fh: Int): Crop {
        var cur = c.copy(
            left = c.left.coerceIn(0f, 1f), top = c.top.coerceIn(0f, 1f),
            right = c.right.coerceIn(0f, 1f), bottom = c.bottom.coerceIn(0f, 1f),
        )
        if (cornersInside(cur, fw, fh)) return cur
        val cx = (cur.left + cur.right) / 2; val cy = (cur.top + cur.bottom) / 2
        val hw = (cur.right - cur.left) / 2; val hh = (cur.bottom - cur.top) / 2
        var lo = 0f; var hi = 1f
        repeat(30) {
            val m = (lo + hi) / 2
            val t = cur.copy(left = cx - hw * m, right = cx + hw * m, top = cy - hh * m, bottom = cy + hh * m)
            if (cornersInside(t, fw, fh)) lo = m else hi = m
        }
        cur = cur.copy(left = cx - hw * lo, right = cx + hw * lo, top = cy - hh * lo, bottom = cy + hh * lo)
        return cur
    }

    /** Largest crop of the preset's aspect, centred, inside the straightened content. */
    fun reset(c: Crop, fw: Int, fh: Int): Crop {
        val a = aspect(c, fw, fh)
        var w = 1f; var h = 1f
        if (a != null) {
            val frameAspect = fw.toFloat() / fh
            if (a > frameAspect) h = frameAspect / a else w = a / frameAspect
        }
        val base = c.copy(left = (1 - w) / 2, right = (1 + w) / 2, top = (1 - h) / 2, bottom = (1 + h) / 2)
        return fitInside(base, fw, fh)
    }

    /** Output size in pixels for a source of sw × sh. */
    fun outputSize(c: Crop, sw: Int, sh: Int): Pair<Int, Int> {
        val (fw, fh) = frameSize(sw, sh, c.rotation)
        return max(1, ((c.right - c.left) * fw).roundToInt()) to max(1, ((c.bottom - c.top) * fh).roundToInt())
    }
}
