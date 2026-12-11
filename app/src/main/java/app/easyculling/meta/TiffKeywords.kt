package app.easyculling.meta

/**
 * EXIF "XPKeywords" (tag 0x9C9E in IFD0, UTF-16LE text; Windows Explorer shows it as "Tags")
 * inside a TIFF structure, i.e. the EXIF block of a JPEG.
 *
 * Changing the value never moves existing data: if the new value fits where the old one was,
 * it is overwritten; otherwise the value and a new copy of IFD0 are appended at the end and the
 * header points to the new IFD0. All other offsets stay valid.
 */
object TiffKeywords {
    const val TAG = 0x9C9E
    private const val TYPE_BYTE = 1

    private class Header(val le: Boolean, val ifd0: Int)

    private fun u16(b: ByteArray, o: Int, le: Boolean): Int {
        val a = b[o].toInt() and 0xFF; val c = b[o + 1].toInt() and 0xFF
        return if (le) a or (c shl 8) else (a shl 8) or c
    }

    private fun u32(b: ByteArray, o: Int, le: Boolean): Long {
        val x = (0..3).map { b[o + it].toLong() and 0xFF }
        return if (le) x[0] or (x[1] shl 8) or (x[2] shl 16) or (x[3] shl 24)
        else (x[0] shl 24) or (x[1] shl 16) or (x[2] shl 8) or x[3]
    }

    private fun p16(v: Int, le: Boolean) =
        if (le) byteArrayOf(v.toByte(), (v shr 8).toByte()) else byteArrayOf((v shr 8).toByte(), v.toByte())

    private fun p32(v: Long, le: Boolean): ByteArray {
        val b = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
        return if (le) b.reversedArray() else b
    }

    private fun header(t: ByteArray): Header? {
        if (t.size < 8) return null
        val le = when {
            t[0] == 'I'.code.toByte() && t[1] == 'I'.code.toByte() -> true
            t[0] == 'M'.code.toByte() && t[1] == 'M'.code.toByte() -> false
            else -> return null
        }
        if (u16(t, 2, le) != 42) return null
        val off = u32(t, 4, le)
        if (off < 8 || off + 2 > t.size) return null
        return Header(le, off.toInt())
    }

    fun encode(keywords: List<String>): ByteArray =
        (keywords.joinToString(";") + "\u0000").toByteArray(Charsets.UTF_16LE)

    fun decode(bytes: ByteArray): List<String> =
        String(bytes, Charsets.UTF_16LE).trimEnd('\u0000').split(';').map { it.trim() }.filter { it.isNotEmpty() }

    /** Keywords stored in the TIFF block, or null when the tag isn't there / the block is unreadable. */
    fun read(t: ByteArray): List<String>? = runCatching {
        val h = header(t) ?: return null
        val n = u16(t, h.ifd0, h.le)
        for (i in 0 until n) {
            val e = h.ifd0 + 2 + i * 12
            if (u16(t, e, h.le) != TAG) continue
            val count = u32(t, e + 4, h.le).toInt()
            val off = if (count <= 4) e + 8 else u32(t, e + 8, h.le).toInt()
            if (off < 0 || off + count > t.size) return null
            return decode(t.copyOfRange(off, off + count))
        }
        null
    }.getOrNull()

    /**
     * Returns a TIFF block with the keywords set (empty list removes the tag), or null when the
     * block can't be parsed safely.
     */
    fun write(t: ByteArray, keywords: List<String>): ByteArray? = runCatching {
        val h = header(t) ?: return null
        val le = h.le
        val n = u16(t, h.ifd0, le)
        if (n <= 0 || n > 1000 || h.ifd0 + 2 + n * 12 + 4 > t.size) return null
        val entries = (0 until n).map { i -> t.copyOfRange(h.ifd0 + 2 + i * 12, h.ifd0 + 2 + i * 12 + 12) }
        val next = u32(t, h.ifd0 + 2 + n * 12, le)
        val existing = entries.indexOfFirst { u16(it, 0, le) == TAG }
        val value = if (keywords.isEmpty()) null else encode(keywords)

        if (value != null && existing >= 0) {
            val e = entries[existing]
            val count = u32(e, 4, le).toInt()
            if (count > 4 && value.size <= count) {
                // Fits where the old value was: overwrite in place (zero-padded), keep the entry.
                val off = u32(e, 8, le).toInt()
                val out = t.copyOf()
                java.util.Arrays.fill(out, off, off + count, 0)
                value.copyInto(out, off)
                return out
            }
        }
        if (value == null && existing < 0) return t

        // Append: [value][new IFD0] at the end, header points to the new IFD0.
        val out = java.io.ByteArrayOutputStream()
        out.write(t)
        if (out.size() % 2 != 0) out.write(0)
        var newEntry: ByteArray? = null
        if (value != null) {
            val valueOff = out.size().toLong()
            out.write(value)
            if (out.size() % 2 != 0) out.write(0)
            newEntry = ByteArray(12).also {
                p16(TAG, le).copyInto(it, 0)
                p16(TYPE_BYTE, le).copyInto(it, 2)
                p32(value.size.toLong(), le).copyInto(it, 4)
                if (value.size <= 4) value.copyInto(it, 8) else p32(valueOff, le).copyInto(it, 8)
            }
        }
        val merged = (entries.filter { u16(it, 0, le) != TAG } + listOfNotNull(newEntry)).sortedBy { u16(it, 0, le) }
        val ifdOff = out.size().toLong()
        out.write(p16(merged.size, le))
        merged.forEach { out.write(it) }
        out.write(p32(next, le))
        val result = out.toByteArray()
        p32(ifdOff, le).copyInto(result, 4)
        result
    }.getOrNull()
}
