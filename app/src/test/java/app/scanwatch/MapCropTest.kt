package app.scanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.mapsforge.core.model.Tile
import org.mapsforge.core.util.MercatorProjection
import org.mapsforge.map.reader.MapFile
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong

/**
 * Crops a real map and reads it back with Mapsforge's own reader. Maps are too big for the
 * repo, so this runs only with -Pmitwit.testMap=/path/to/berlin.map (from
 * download.mapsforge.org/maps/v5/europe/germany/berlin.map).
 */
class MapCropTest {
    @Test
    fun croppedBlocksMatchTheOriginal() {
        val path = System.getProperty("mitwit.testMap")
        assumeTrue("set -Pmitwit.testMap", path != null && File(path).exists())
        val original = File(path!!)
        val raf = RandomAccessFile(original, "r")
        val crop = MapCrop { from, len -> ByteArray(len).also { synchronized(raf) { raf.seek(from); raf.readFully(it) } } }

        val lat = 52.5163; val lon = 13.3777 // Brandenburger Tor
        val h = crop.header()
        val box = MapCrop.around(lat, lon, 8.0)
        val (size, write) = crop.plan(h, box)
        val out = File.createTempFile("crop", ".map")
        val done = AtomicLong()
        RandomAccessFile(out, "rw").use { write(it, done) }
        assertEquals(size, out.length())
        assertEquals(size, done.get())
        assertTrue("crop ${size / 1_000_000} MB of ${original.length() / 1_000_000} MB", size < original.length() * 2 / 3)

        val a = MapFile(original)
        val b = MapFile(out)
        for (zoom in listOf(8, 11, 12, 14, 16)) {
            val z = zoom.toByte()
            val x = MercatorProjection.longitudeToTileX(lon, z)
            val y = MercatorProjection.latitudeToTileY(lat, z)
            for (dx in -1..1) for (dy in -1..1) {
                val t = Tile(x + dx, y + dy, z, 256)
                val ra = a.readMapData(t)
                val rb = b.readMapData(t)
                val bb = t.boundingBox
                val inside = bb.minLatitude > box[0] && bb.minLongitude > box[1] && bb.maxLatitude < box[2] && bb.maxLongitude < box[3]
                if (inside) {
                    // Tiles inside the box read exactly as from the original.
                    assertEquals("ways at $t", ra.ways.size, rb.ways.size)
                    assertEquals("pois at $t", ra.pois.size, rb.pois.size)
                    assertEquals("water at $t", ra.isWater, rb.isWater)
                    assertTrue("expected data at $t", rb.ways.isNotEmpty())
                } else {
                    // Tiles crossing the box edge keep only the part inside it.
                    assertTrue("ways at $t", rb.ways.size in (if (dx == 0 && dy == 0) 1 else 0)..ra.ways.size)
                }
            }
        }
        // Well outside the box (20 km west) there's nothing.
        val far = Tile(MercatorProjection.longitudeToTileX(lon - 0.3, 14.toByte()), MercatorProjection.latitudeToTileY(lat, 14.toByte()), 14, 256)
        assertTrue(b.readMapData(far).ways.isEmpty())
        a.close(); b.close(); out.delete()
    }
}
