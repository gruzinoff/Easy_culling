package app.easyculling.meta

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Reads/writes the app's metadata inside a JPEG: XMP (rating, colour label, keywords) and,
 * for keywords, also EXIF XPKeywords and IPTC keywords.
 *
 * Writing strategy:
 *  - If only the XMP packet changes and it fits in its existing segment, it is overwritten in
 *    place (a few KB of the header; the rest of the file is untouched).
 *  - Otherwise the header segments are rebuilt into a temp file (image data and any trailer,
 *    e.g. Samsung/motion-photo data, copied verbatim), verified, and atomically renamed over the
 *    original. The modification date is preserved.
 */
object JpegXmp {
    private val HEADER = (Xmp.NS_XMP + "\u0000").toByteArray(Charsets.ISO_8859_1)
    private val EXIF = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1)

    private class Segment(val marker: Int, val offset: Long, val length: Int) {
        /** Total size including the 0xFF marker bytes. */
        val end: Long get() = offset + 2 + length
    }

    private fun scan(raf: RandomAccessFile): Pair<List<Segment>, Long> {
        raf.seek(0)
        if (raf.readUnsignedShort() != 0xFFD8) throw IOException("Not a JPEG")
        val segs = ArrayList<Segment>()
        var pos = 2L
        val size = raf.length()
        while (pos + 4 <= size) {
            raf.seek(pos)
            if (raf.read() != 0xFF) break
            var marker = raf.read()
            while (marker == 0xFF) { pos++; marker = raf.read() }
            if (marker == 0xDA || marker == 0xD9 || marker < 0) break
            if (marker in 0xD0..0xD7 || marker == 0x01) { pos += 2; continue }
            val len = raf.readUnsignedShort()
            if (len < 2) throw IOException("Bad segment length")
            segs += Segment(marker, pos, len)
            pos += 2 + len
        }
        return segs to pos
    }

    private fun payloadBytes(raf: RandomAccessFile, s: Segment): ByteArray {
        val buf = ByteArray(s.length - 2)
        raf.seek(s.offset + 4)
        raf.readFully(buf)
        return buf
    }

    private fun startsWith(raf: RandomAccessFile, s: Segment, prefix: ByteArray): Boolean {
        if (s.length - 2 < prefix.size) return false
        raf.seek(s.offset + 4)
        val buf = ByteArray(prefix.size)
        raf.readFully(buf)
        return buf.contentEquals(prefix)
    }

    private fun isXmp(raf: RandomAccessFile, s: Segment) = s.marker == 0xE1 && startsWith(raf, s, HEADER)
    private fun isExif(raf: RandomAccessFile, s: Segment) = s.marker == 0xE1 && startsWith(raf, s, EXIF)
    private fun isIptc(raf: RandomAccessFile, s: Segment) = s.marker == 0xED && startsWith(raf, s, IptcKeywords.HEADER)

    private fun xmpText(raf: RandomAccessFile, s: Segment): String {
        val p = payloadBytes(raf, s)
        return String(p, HEADER.size, p.size - HEADER.size, Charsets.UTF_8)
    }

    fun read(file: File): String? = RandomAccessFile(file, "r").use { raf ->
        scan(raf).first.firstOrNull { isXmp(raf, it) }?.let { xmpText(raf, it) }
    }

    /** All metadata the app uses; keywords from XMP, else IPTC, else EXIF XPKeywords. */
    fun readAll(file: File): Xmp.Values = RandomAccessFile(file, "r").use { raf ->
        val segs = scan(raf).first
        val v = Xmp.read(segs.firstOrNull { isXmp(raf, it) }?.let { xmpText(raf, it) })
        if (v.keywords != null) return v
        val iptc = segs.firstOrNull { isIptc(raf, it) }?.let { IptcKeywords.read(payloadBytes(raf, it)) }
        val xp = iptc ?: segs.firstOrNull { isExif(raf, it) }?.let {
            val p = payloadBytes(raf, it)
            TiffKeywords.read(p.copyOfRange(EXIF.size, p.size))
        }
        v.copy(keywords = xp)
    }

    /**
     * Writes rating, colour label and (unless [keywords] is null = leave untouched) keywords.
     */
    fun write(file: File, rating: Int, label: Int, keywords: List<String>? = null) {
        val mtime = file.lastModified()
        val newXml: String
        val plan = ArrayList<Pair<Segment?, ByteArray>>() // (segment to replace or null=insert, new segment bytes)
        var insertAt: Long
        RandomAccessFile(file, "rw").use { raf ->
            val segs = scan(raf).first
            val xmpSeg = segs.firstOrNull { isXmp(raf, it) }
            val exifSeg = segs.firstOrNull { isExif(raf, it) }
            val iptcSeg = segs.firstOrNull { isIptc(raf, it) }
            newXml = Xmp.update(xmpSeg?.let { xmpText(raf, it) }, rating, label, keywords)

            // EXIF / IPTC only need touching when keywords are given and differ.
            var newExif: ByteArray? = null
            var newIptc: ByteArray? = null
            if (keywords != null) {
                if (exifSeg != null) {
                    val p = payloadBytes(raf, exifSeg)
                    val tiff = p.copyOfRange(EXIF.size, p.size)
                    if ((TiffKeywords.read(tiff) ?: emptyList()) != keywords) {
                        TiffKeywords.write(tiff, keywords)?.let { t ->
                            val payload = EXIF + t
                            if (payload.size + 2 <= 0xFFFF) newExif = payload
                        }
                    }
                }
                val oldIptc = iptcSeg?.let { payloadBytes(raf, it) }
                if ((oldIptc?.let { IptcKeywords.read(it) } ?: emptyList()) != keywords) {
                    IptcKeywords.write(oldIptc, keywords)?.let { if (it.size + 2 <= 0xFFFF) newIptc = it }
                }
            }

            if (newExif == null && newIptc == null && xmpSeg != null) {
                val bytes = Xmp.encodePadded(newXml, xmpSeg.length - 2 - HEADER.size)
                if (bytes != null) {
                    raf.seek(xmpSeg.offset + 4 + HEADER.size)
                    raf.write(bytes)
                    raf.fd.sync()
                    file.setLastModified(mtime)
                    return
                }
            }

            fun segment(marker: Int, payload: ByteArray): ByteArray {
                val len = payload.size + 2
                if (len > 0xFFFF) throw IOException("Metadata too large for a JPEG segment")
                return byteArrayOf(0xFF.toByte(), marker.toByte(), (len shr 8).toByte(), len.toByte()) + payload
            }
            val xmpBytes = segment(0xE1, HEADER + Xmp.encodeWithSlack(newXml))
            newExif?.let { plan += exifSeg to segment(0xE1, it) }
            if (xmpSeg != null) plan += xmpSeg to xmpBytes
            newIptc?.let { plan += iptcSeg to segment(0xED, it) }
            // New segments go after the leading run of APP0/APP1 (JFIF/EXIF/XMP) segments.
            var ins = 2L
            for (s in segs) { if (s.marker == 0xE0 || s.marker == 0xE1) ins = s.end else break }
            insertAt = ins
            if (xmpSeg == null) plan += null to xmpBytes
            // (an IPTC segment that didn't exist is in the plan with segment == null as well)
        }

        val tmp = File(file.parentFile, ".${file.name}.ectmp")
        try {
            RandomAccessFile(file, "r").use { src ->
                FileOutputStream(tmp).use { out ->
                    val inCh = src.channel
                    val outCh = out.channel
                    val replaced = plan.mapNotNull { it.first }.associateBy { it.offset }
                    val replacement = plan.filter { it.first != null }.associate { it.first!!.offset to it.second }
                    val inserts = plan.filter { it.first == null }.map { it.second }
                    out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
                    // Walk the header region, replacing/inserting segments.
                    var pos = 2L
                    val segs = RandomAccessFile(file, "r").use { scan(it).first }
                    var insertedNew = false
                    fun writeInserts() {
                        if (!insertedNew) { inserts.forEach { out.write(it) }; insertedNew = true }
                    }
                    if (insertAt == 2L) writeInserts()
                    for (s in segs) {
                        if (s.offset > pos) JpegXmp.transfer(inCh, pos, s.offset - pos, outCh)
                        val r = replacement[s.offset]
                        if (r != null && replaced.containsKey(s.offset)) out.write(r)
                        else JpegXmp.transfer(inCh, s.offset, s.end - s.offset, outCh)
                        pos = s.end
                        if (pos == insertAt) writeInserts()
                    }
                    writeInserts()
                    // Image data and anything after it, verbatim.
                    JpegXmp.transfer(inCh, pos, src.length() - pos, outCh)
                    out.fd.sync()
                }
            }
            // Verify before replacing the original.
            val check = readAll(tmp)
            if (check.rating != rating.coerceIn(0, 5) || check.label != label ||
                (keywords != null && (check.keywords ?: emptyList()) != keywords.map { it.trim() }.filter { it.isNotEmpty() }.distinct())
            ) throw IOException("Verification failed while writing ${file.name}")
            if (!tmp.renameTo(file)) throw IOException("Could not replace ${file.name}")
            file.setLastModified(mtime)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    internal fun transfer(
        src: java.nio.channels.FileChannel, from: Long, count: Long, dst: java.nio.channels.WritableByteChannel,
    ) {
        var pos = from
        var left = count
        while (left > 0) {
            val n = src.transferTo(pos, left, dst)
            if (n <= 0) throw IOException("Short transfer")
            pos += n; left -= n
        }
    }
}
