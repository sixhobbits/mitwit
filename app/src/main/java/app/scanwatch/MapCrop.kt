package app.scanwatch

import org.mapsforge.core.util.MercatorProjection
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/** Byte ranges of a remote (or local) file. */
fun interface Ranges {
    fun read(from: Long, len: Int): ByteArray
}

/**
 * Cuts a box out of a Mapsforge v3–v5 .map file by reading only the parts it needs, so a
 * 50 km area of a 560 MB country map is a few tens of MB downloaded.
 *
 * A map file is a header followed by one sub-file per zoom interval. Each sub-file is an
 * index of 5-byte block offsets (row by row over the map's bounding box at the interval's
 * base zoom; the top bit marks all-water blocks) followed by the blocks, and every block is
 * self-contained (coordinates are relative to the block). So the crop is the same header with
 * a smaller bounding box, and per sub-file the index and the blocks of the rows and columns
 * inside the box, each row of blocks being one contiguous byte range of the original.
 */
class MapCrop(private val src: Ranges) {
    class Interval(val configAt: Int, val baseZoom: Int, val start: Long, val size: Long)

    class Header(val bytes: ByteArray, val minLat: Double, val minLon: Double, val maxLat: Double, val maxLon: Double,
                 val tileSize: Int, val debug: Boolean, val startPosAt: Int?, val intervals: List<Interval>)

    /** One sub-file of the crop: its new index, and the original byte range of each row of blocks. */
    private class Part(val index: ByteArray, val rows: List<LongRange>) {
        val size get() = index.size + rows.sumOf { it.last - it.first + 1 }
    }

    fun header(): Header {
        val size = ByteBuffer.wrap(src.read(20, 4)).int
        val b = src.read(0, 24 + size)
        val buf = ByteBuffer.wrap(b)
        if (String(b, 0, 20, Charsets.US_ASCII) != "mapsforge binary OSM") throw IOException("not a Mapsforge map")
        buf.position(28)
        buf.long // file size
        buf.long // creation date
        val minLat = buf.int / 1e6; val minLon = buf.int / 1e6; val maxLat = buf.int / 1e6; val maxLon = buf.int / 1e6
        val tileSize = buf.short.toInt()
        skipString(buf) // projection
        val flags = buf.get().toInt()
        var startPosAt: Int? = null
        if (flags and 0x40 != 0) { startPosAt = buf.position(); buf.position(buf.position() + 8) }
        if (flags and 0x20 != 0) buf.get()
        if (flags and 0x10 != 0) skipString(buf)
        if (flags and 0x08 != 0) skipString(buf)
        if (flags and 0x04 != 0) skipString(buf)
        repeat(2) { repeat(buf.short.toInt()) { skipString(buf) } } // POI tags, way tags
        val intervals = (0 until buf.get().toInt()).map {
            val at = buf.position()
            val base = buf.get().toInt()
            buf.get(); buf.get() // min, max zoom
            Interval(at, base, buf.long, buf.long)
        }
        return Header(b, minLat, minLon, maxLat, maxLon, tileSize, flags and 0x80 != 0, startPosAt, intervals)
    }

    /**
     * Plans the crop of [h] to [box] (minLat, minLon, maxLat, maxLon, clipped to the map), reading
     * the sub-file indexes; returns the final file size and a function that writes the file.
     */
    fun plan(h: Header, box: DoubleArray): Pair<Long, (RandomAccessFile, AtomicLong) -> Unit> {
        // Rounded to microdegrees as stored, so tile ranges match what the reader computes.
        val micro = { d: Double -> (d * 1e6).toInt() / 1e6 }
        val minLat = micro(max(box[0], h.minLat)); val minLon = micro(max(box[1], h.minLon))
        val maxLat = micro(min(box[2], h.maxLat)); val maxLon = micro(min(box[3], h.maxLon))
        if (minLat >= maxLat || minLon >= maxLon) throw IOException("that area isn't on this map")
        val parts = h.intervals.map { iv -> part(h, iv, minLat, minLon, maxLat, maxLon) }
        val total = h.bytes.size + parts.sumOf { it.size }

        val head = h.bytes.copyOf()
        val hb = ByteBuffer.wrap(head)
        hb.putLong(28, total)
        hb.putInt(44, Math.round(minLat * 1e6).toInt()); hb.putInt(48, Math.round(minLon * 1e6).toInt())
        hb.putInt(52, Math.round(maxLat * 1e6).toInt()); hb.putInt(56, Math.round(maxLon * 1e6).toInt())
        h.startPosAt?.let { hb.putInt(it, ((minLat + maxLat) / 2 * 1e6).toInt()); hb.putInt(it + 4, ((minLon + maxLon) / 2 * 1e6).toInt()) }
        var pos = head.size.toLong()
        for ((iv, p) in h.intervals.zip(parts)) {
            hb.putLong(iv.configAt + 3, pos)
            hb.putLong(iv.configAt + 11, p.size)
            pos += p.size
        }

        return total to { out, done ->
            out.setLength(total)
            out.seek(0)
            out.write(head)
            done.addAndGet(head.size.toLong())
            val pool = Executors.newFixedThreadPool(8)
            try {
                for (p in parts) {
                    out.write(p.index)
                    done.addAndGet(p.index.size.toLong())
                    val rows = p.rows.map { r -> pool.submit<ByteArray> { src.read(r.first, (r.last - r.first + 1).toInt()) } }
                    for (f in rows) {
                        val bytes = try { f.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
                        out.write(bytes)
                        done.addAndGet(bytes.size.toLong())
                    }
                }
            } finally { pool.shutdownNow() }
        }
    }

    private fun part(h: Header, iv: Interval, minLat: Double, minLon: Double, maxLat: Double, maxLon: Double): Part {
        val z = iv.baseZoom.toByte()
        val tiles = { la0: Double, lo0: Double, la1: Double, lo1: Double ->
            intArrayOf(MercatorProjection.longitudeToTileX(lo0, z), MercatorProjection.latitudeToTileY(la1, z),
                MercatorProjection.longitudeToTileX(lo1, z), MercatorProjection.latitudeToTileY(la0, z))
        }
        val (oL, oT, oR, oB) = tiles(h.minLat, h.minLon, h.maxLat, h.maxLon).toList()
        val (nL, nT, nR, nB) = tiles(minLat, minLon, maxLat, maxLon).toList()
        val oW = oR - oL + 1
        val blocks = oW.toLong() * (oB - oT + 1)
        val sig = if (h.debug) 16 else 0

        // Original index entries from (nT, oL) to one past (nB, nR); the entry after a block gives its end.
        val first = (nT - oT).toLong() * oW
        val last = min((nB - oT).toLong() * oW + (nR - oL) + 1, blocks)
        val raw = src.read(iv.start + sig + first * 5, ((last - first + 1).coerceAtMost(blocks - first) * 5).toInt())
        fun entry(block: Long): Long {
            if (block >= blocks) return iv.size
            val i = ((block - first) * 5).toInt()
            var v = 0L
            for (k in 0 until 5) v = (v shl 8) or (raw[i + k].toLong() and 0xff)
            return v
        }
        val offset = { v: Long -> v and 0x7FFFFFFFFFL }

        val nW = nR - nL + 1
        val index = ByteBuffer.allocate(sig + nW * (nB - nT + 1) * 5)
        if (h.debug) index.put("+++IndexStart+++".toByteArray(Charsets.US_ASCII))
        val rows = ArrayList<LongRange>()
        var next = index.capacity().toLong()
        for (y in nT..nB) {
            val rowFirst = (y - oT).toLong() * oW + (nL - oL)
            val rowStart = offset(entry(rowFirst))
            for (x in 0 until nW) {
                val v = entry(rowFirst + x)
                val nv = (v and 0x8000000000L) or (next + offset(v) - rowStart)
                for (k in 4 downTo 0) index.put((nv shr (8 * k)).toByte())
            }
            val rowEnd = offset(entry(rowFirst + nW))
            if (rowEnd > rowStart) rows.add(iv.start + rowStart until iv.start + rowEnd)
            next += rowEnd - rowStart
        }
        return Part(index.array(), rows)
    }

    private fun skipString(buf: ByteBuffer) {
        var len = 0; var shift = 0
        while (true) {
            val b = buf.get().toInt() and 0xff
            len = len or ((b and 0x7f) shl shift)
            if (b and 0x80 == 0) break
            shift += 7
        }
        buf.position(buf.position() + len)
    }

    companion object {
        /** A square of ±[km] around a point, as minLat, minLon, maxLat, maxLon. */
        fun around(lat: Double, lon: Double, km: Double): DoubleArray {
            val dLat = km / 111.32
            val dLon = km / (111.32 * cos(Math.toRadians(lat)))
            return doubleArrayOf(lat - dLat, lon - dLon, lat + dLat, lon + dLon)
        }
    }
}
