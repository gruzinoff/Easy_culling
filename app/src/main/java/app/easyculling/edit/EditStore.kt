package app.easyculling.edit

import android.content.Context
import app.easyculling.data.AppLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Keeps each photo's edit steps (keyed by the original file path) so Edit can be reopened. */
class EditStore(context: Context) {
    private val dir = File(context.filesDir, "edits").apply { mkdirs() }

    private fun fileFor(path: String): File {
        val hash = MessageDigest.getInstance("SHA-1").digest(path.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, "$hash.json")
    }

    fun load(path: String): EditState? = runCatching {
        val f = fileFor(path)
        if (!f.exists()) null else decode(JSONObject(f.readText()))
    }.onFailure { AppLog.e("Edit state load failed", it) }.getOrNull()

    /** Forgets a photo's edit steps (after saving, the next edit starts from defaults). */
    fun clear(path: String) {
        runCatching { fileFor(path).delete() }
    }

    fun save(path: String, s: EditState) {
        runCatching {
            val f = fileFor(path)
            val tmp = File(f.path + ".tmp")
            tmp.writeText(encode(s).toString())
            tmp.renameTo(f)
        }.onFailure { AppLog.e("Edit state save failed", it) }
    }

    private fun adjustJson(a: Adjust) = JSONObject().apply { a.values.forEach { (k, v) -> put(k.name, v.toDouble()) } }
    private fun adjustOf(o: JSONObject?): Adjust {
        if (o == null) return Adjust()
        val m = HashMap<Param, Float>()
        o.keys().forEach { k -> runCatching { m[Param.valueOf(k)] = o.getDouble(k).toFloat() } }
        return Adjust(m)
    }

    private fun encode(s: EditState) = JSONObject().apply {
        put("crop", JSONObject().apply {
            put("rotation", s.crop.rotation); put("straighten", s.crop.straighten.toDouble())
            put("l", s.crop.left.toDouble()); put("t", s.crop.top.toDouble())
            put("r", s.crop.right.toDouble()); put("b", s.crop.bottom.toDouble())
            put("ratio", s.crop.ratio.name); put("flipped", s.crop.flipped)
        })
        put("global", adjustJson(s.global))
        put("layers", JSONArray().apply {
            s.layers.forEach { l ->
                put(JSONObject().apply {
                    put("id", l.id); put("adjust", adjustJson(l.adjust)); put("invert", l.invert)
                    put("strokes", JSONArray().apply {
                        l.strokes.forEach { st ->
                            put(JSONObject().apply {
                                put("r", st.radius.toDouble()); put("e", st.erase)
                                put("p", JSONArray().apply { st.points.forEach { put(it.toDouble()) } })
                            })
                        }
                    })
                    put("wand", JSONArray().apply { l.wandPoints.forEach { (x, y) -> put(JSONArray().put(x.toDouble()).put(y.toDouble())) } })
                })
            }
        })
    }

    private fun decode(o: JSONObject): EditState {
        val c = o.optJSONObject("crop")
        val crop = if (c == null) Crop() else Crop(
            rotation = c.optInt("rotation"), straighten = c.optDouble("straighten").toFloat(),
            left = c.optDouble("l", 0.0).toFloat(), top = c.optDouble("t", 0.0).toFloat(),
            right = c.optDouble("r", 1.0).toFloat(), bottom = c.optDouble("b", 1.0).toFloat(),
            ratio = runCatching { Ratio.valueOf(c.getString("ratio")) }.getOrDefault(Ratio.ORIGINAL),
            flipped = c.optBoolean("flipped"),
        )
        val la = o.optJSONArray("layers") ?: JSONArray()
        val layers = (0 until la.length()).map { i ->
            val l = la.getJSONObject(i)
            val sa = l.optJSONArray("strokes") ?: JSONArray()
            val strokes = (0 until sa.length()).map { j ->
                val s = sa.getJSONObject(j)
                val p = s.getJSONArray("p")
                Stroke(FloatArray(p.length()) { p.getDouble(it).toFloat() }, s.getDouble("r").toFloat(), s.optBoolean("e"))
            }
            val wa = l.optJSONArray("wand") ?: JSONArray()
            val wand = (0 until wa.length()).map { j -> wa.getJSONArray(j).let { it.getDouble(0).toFloat() to it.getDouble(1).toFloat() } }
            Layer(l.getInt("id"), adjustOf(l.optJSONObject("adjust")), strokes, wand, l.optBoolean("invert"))
        }
        return EditState(crop, adjustOf(o.optJSONObject("global")), layers)
    }
}
