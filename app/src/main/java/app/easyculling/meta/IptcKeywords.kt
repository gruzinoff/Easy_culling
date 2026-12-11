package app.easyculling.meta

import java.io.ByteArrayOutputStream

/**
 * IPTC keywords (IIM dataset 2:25) inside a JPEG's APP13 "Photoshop 3.0" segment.
 * Other Photoshop resources and other IPTC fields (caption, credit…) are kept.
 */
object IptcKeywords {
    val HEADER = "Photoshop 3.0\u0000".toByteArray(Charsets.ISO_8859_1)
    private const val RES_IPTC = 0x0404
    private const val RES_DIGEST = 0x0425 // IPTC MD5 digest; dropped when IPTC changes
    private val UTF8_MARKER = byteArrayOf(0x1B, 0x25, 0x47) // ESC % G

    private class Resource(val id: Int, val name: ByteArray, val data: ByteArray)
    private class DataSet(val record: Int, val num: Int, val data: ByteArray)

    private fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
    private fun u32(b: ByteArray, o: Int) =
        ((b[o].toLong() and 0xFF) shl 24) or ((b[o + 1].toLong() and 0xFF) shl 16) or
            ((b[o + 2].toLong() and 0xFF) shl 8) or (b[o + 3].toLong() and 0xFF)

    fun isIptcSegment(payload: ByteArray) =
        payload.size >= HEADER.size && payload.copyOfRange(0, HEADER.size).contentEquals(HEADER)

    private fun parseResources(payload: ByteArray): List<Resource>? {
        if (!isIptcSegment(payload)) return null
        val list = ArrayList<Resource>()
        var p = HEADER.size
        while (p + 12 <= payload.size) {
            if (String(payload, p, 4, Charsets.ISO_8859_1) != "8BIM") return null
            val id = u16(payload, p + 4)
            val nameLen = payload[p + 6].toInt() and 0xFF
            var namePart = 1 + nameLen
            if (namePart % 2 != 0) namePart++
            val name = payload.copyOfRange(p + 6, p + 6 + namePart)
            val sizeOff = p + 6 + namePart
            if (sizeOff + 4 > payload.size) return null
            val size = u32(payload, sizeOff).toInt()
            val dataOff = sizeOff + 4
            if (size < 0 || dataOff + size > payload.size) return null
            list += Resource(id, name, payload.copyOfRange(dataOff, dataOff + size))
            p = dataOff + size + (size % 2)
        }
        return list
    }

    private fun parseDataSets(iim: ByteArray): List<DataSet> {
        val out = ArrayList<DataSet>()
        var p = 0
        while (p + 5 <= iim.size && iim[p] == 0x1C.toByte()) {
            val rec = iim[p + 1].toInt() and 0xFF
            val num = iim[p + 2].toInt() and 0xFF
            val len = u16(iim, p + 3)
            if (len and 0x8000 != 0 || p + 5 + len > iim.size) break // extended datasets: not used here
            out += DataSet(rec, num, iim.copyOfRange(p + 5, p + 5 + len))
            p += 5 + len
        }
        return out
    }

    /** Keywords in an APP13 payload, or null when there are none / it isn't IPTC. */
    fun read(payload: ByteArray): List<String>? {
        val res = parseResources(payload) ?: return null
        val iim = res.firstOrNull { it.id == RES_IPTC }?.data ?: return null
        val sets = parseDataSets(iim)
        val utf8 = sets.any { it.record == 1 && it.num == 90 && it.data.contentEquals(UTF8_MARKER) }
        val cs = if (utf8) Charsets.UTF_8 else Charsets.ISO_8859_1
        val kw = sets.filter { it.record == 2 && it.num == 25 }.map { String(it.data, cs).trim() }.filter { it.isNotEmpty() }
        return kw.ifEmpty { null }
    }

    /**
     * A new APP13 payload with the keywords replaced (keeping everything else), or null when there
     * is nothing to write (no existing segment and no keywords) or the existing one can't be parsed.
     */
    fun write(payload: ByteArray?, keywords: List<String>): ByteArray? {
        val resources = if (payload == null) emptyList() else (parseResources(payload) ?: return null)
        if (payload == null && keywords.isEmpty()) return null
        val oldIim = resources.firstOrNull { it.id == RES_IPTC }?.data
        val kept = oldIim?.let { parseDataSets(it) }.orEmpty()
            .filter { !(it.record == 2 && it.num == 25) && !(it.record == 1 && it.num == 90) }
        // Existing text in other datasets keeps its old encoding; we only declare UTF-8 when the
        // remaining datasets are pure ASCII, so nothing gets misread.
        val keptAscii = kept.all { ds -> ds.record != 2 || ds.data.all { it >= 0 } }
        val iim = ByteArrayOutputStream()
        fun ds(rec: Int, num: Int, data: ByteArray) {
            iim.write(0x1C); iim.write(rec); iim.write(num)
            iim.write(data.size shr 8); iim.write(data.size and 0xFF); iim.write(data)
        }
        if (keptAscii && keywords.isNotEmpty()) ds(1, 90, UTF8_MARKER)
        kept.filter { it.record == 1 }.forEach { ds(it.record, it.num, it.data) }
        if (kept.none { it.record == 2 && it.num == 0 }) ds(2, 0, byteArrayOf(0, 4))
        kept.filter { it.record == 2 }.forEach { ds(it.record, it.num, it.data) }
        val cs = if (keptAscii) Charsets.UTF_8 else Charsets.ISO_8859_1
        keywords.forEach { k ->
            var b = k.toByteArray(cs)
            if (b.size > 64) b = b.copyOf(64) // IIM limit for 2:25
            ds(2, 25, b)
        }
        val newIim = iim.toByteArray()

        val out = ByteArrayOutputStream()
        out.write(HEADER)
        fun res(id: Int, name: ByteArray, data: ByteArray) {
            out.write("8BIM".toByteArray(Charsets.ISO_8859_1))
            out.write(id shr 8); out.write(id and 0xFF)
            out.write(name)
            out.write(data.size ushr 24); out.write(data.size ushr 16 and 0xFF); out.write(data.size ushr 8 and 0xFF); out.write(data.size and 0xFF)
            out.write(data)
            if (data.size % 2 != 0) out.write(0)
        }
        var wrote = false
        for (r in resources) {
            when (r.id) {
                RES_DIGEST -> {}
                RES_IPTC -> { res(RES_IPTC, r.name, newIim); wrote = true }
                else -> res(r.id, r.name, r.data)
            }
        }
        if (!wrote) res(RES_IPTC, byteArrayOf(0, 0), newIim)
        return out.toByteArray()
    }
}
