package app.scanwatch

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class MapSearchTest {
    private val all = File("src/main/assets/maps.tsv").readLines().map {
        val (p, b) = it.split('\t')
        MapEntry(p, b.toLong())
    }

    @Test
    fun findsSouthAfrica() {
        val r = MapEntry.search(all, "south africa")
        assertEquals("africa/south-africa-and-lesotho.map", r.first().path)
        assertEquals("South Africa And Lesotho", r.first().name)
        assertEquals("Africa", r.first().region)
    }

    @Test
    fun nameMatchesRankFirst() {
        val r = MapEntry.search(all, "berlin")
        assertEquals("europe/germany/berlin.map", r.first().path)
        assertEquals("Europe / Germany", r.first().region)
    }

    @Test
    fun blankQueryShowsNothing() = assertEquals(0, MapEntry.search(all, "  ").size)
}
