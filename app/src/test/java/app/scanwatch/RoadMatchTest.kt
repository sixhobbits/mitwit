package app.scanwatch

import org.junit.Assume.assumeTrue
import org.junit.Test
import org.mapsforge.core.model.Tile
import org.mapsforge.core.util.MercatorProjection
import org.mapsforge.map.reader.MapFile
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min

/**
 * Analysis tool: map-matches a dumped run onto the roads of a map (hidden Markov model,
 * Newson & Krumm) and prints the distance along the roads, to compare with what RunStats
 * measures from GPS. Needs -Pmitwit.testRun=run.csv and -Pmitwit.testMap=area.map (cropped
 * from the South Africa map around the run's start if the file doesn't exist yet).
 */
class RoadMatchTest {
    private class Edge(val a: Int, val b: Int, val len: Double)
    private class Cand(val edge: Edge, val t: Double, val dist: Double)

    private val nodes = ArrayList<DoubleArray>() // x, y metres
    private val ids = HashMap<Long, Int>()
    private val adj = ArrayList<ArrayList<Edge>>()
    private val edges = ArrayList<Edge>()
    private var lat0 = 0.0; private var lon0 = 0.0; private var k = 1.0

    private fun xy(lat: Double, lon: Double) = doubleArrayOf((lon - lon0) * 111_320 * k, (lat - lat0) * 111_320)

    private fun node(lat: Double, lon: Double): Int {
        val key = Math.round(lat * 1e6) * 1_000_000_000L + Math.round(lon * 1e6)
        return ids.getOrPut(key) { nodes.add(xy(lat, lon)); adj.add(ArrayList()); nodes.size - 1 }
    }

    @Test
    fun matchRunToRoads() {
        val runPath = System.getProperty("mitwit.testRun")
        val mapPath = System.getProperty("mitwit.testMap")
        assumeTrue(runPath != null && mapPath != null)
        val fixes = File(runPath!!).readLines().drop(1).map { line ->
            val c = line.split(',')
            Fix(c[0].toLong(), c[1].toDouble(), c[2].toDouble(), c[3].toDoubleOrNull(), c[4].toFloat(), c[5].toFloatOrNull(), c[6].toFloatOrNull())
        }
        lat0 = fixes[0].lat; lon0 = fixes[0].lon; k = cos(Math.toRadians(lat0))
        val mapFile = File(mapPath!!)
        if (!mapFile.exists()) crop(mapFile, lat0, lon0)

        // Road graph from every highway in the tiles around the run.
        val z: Byte = 16
        val lats = fixes.map { it.lat }; val lons = fixes.map { it.lon }
        val ul = Tile(MercatorProjection.longitudeToTileX(lons.min() - 0.005, z), MercatorProjection.latitudeToTileY(lats.max() + 0.005, z), z, 256)
        val lr = Tile(MercatorProjection.longitudeToTileX(lons.max() + 0.005, z), MercatorProjection.latitudeToTileY(lats.min() - 0.005, z), z, 256)
        val data = MapFile(mapFile).readMapData(ul, lr)
        val seen = HashSet<Long>()
        for (w in data.ways) {
            if (w.tags.none { it.key == "highway" }) continue
            for (line in w.latLongs) for (i in 0 until line.size - 1) {
                val a = node(line[i].latitude, line[i].longitude)
                val b = node(line[i + 1].latitude, line[i + 1].longitude)
                if (a == b || !seen.add(min(a, b).toLong() * 10_000_000 + maxOf(a, b))) continue
                val e = Edge(a, b, dist(nodes[a], nodes[b]))
                edges.add(e); adj[a].add(e); adj[b].add(e)
            }
        }
        println("ROAD graph: ${nodes.size} nodes, ${edges.size} edges")

        // Samples every 3 s from the cleaned fixes.
        val clean = RunStats.clean(fixes)
        val samples = ArrayList<Fix>()
        for (f in clean) if (samples.isEmpty() || f.t - samples.last().t >= 3000) samples.add(f)

        // Viterbi over road candidates within 40 m of each sample.
        val sigma = 10.0; val beta = 8.0
        var cands = candidates(samples[0])
        var score = cands.map { emission(it, sigma) }.toDoubleArray()
        val back = ArrayList<IntArray>()
        val layers = arrayListOf(cands)
        var prev = samples[0]
        var skipped = 0
        for (i in 1 until samples.size) {
            val next = candidates(samples[i])
            if (next.isEmpty()) { skipped++; continue }
            val gc = dist(xy(prev.lat, prev.lon), xy(samples[i].lat, samples[i].lon))
            prev = samples[i]
            val ns = DoubleArray(next.size) { Double.NEGATIVE_INFINITY }
            val bp = IntArray(next.size)
            for ((pi, p) in cands.withIndex()) {
                val sp = shortest(p)
                for ((ni, n) in next.withIndex()) {
                    val r = route(p, n, sp)
                    val s = score[pi] - abs(r - gc) / beta + emission(n, sigma)
                    if (s > ns[ni]) { ns[ni] = s; bp[ni] = pi }
                }
            }
            back.add(bp); layers.add(next); cands = next; score = ns
        }
        var idx = score.indices.maxBy { score[it] }
        val path = ArrayList<Cand>()
        for (l in layers.indices.reversed()) {
            path.add(layers[l][idx])
            if (l > 0) idx = back[l - 1][idx]
        }
        path.reverse()
        var road = 0.0
        for (i in 1 until path.size) road += route(path[i - 1], path[i], shortest(path[i - 1]))
        val stats = RunStats(fixes)
        println("ROAD samples=${samples.size} matched=${path.size} skipped=$skipped road=%.0f m  app=%.0f m  raw=%.0f m".format(
            road, stats.distance, fixes.zipWithNext().sumOf { (a, b) -> RunStats.haversine(a.lat, a.lon, b.lat, b.lon) }))
        System.getProperty("mitwit.svg")?.let { svg(File(it), fixes, path) }
        println("ROAD pace over elapsed %s, over app moving time %s".format(pace(stats.elapsedSecs / road * 1000), pace(stats.movingSecs / road * 1000)))
    }

    private fun point(c: Cand): DoubleArray {
        val a = nodes[c.edge.a]; val b = nodes[c.edge.b]
        return doubleArrayOf(a[0] + c.t * (b[0] - a[0]), a[1] + c.t * (b[1] - a[1]))
    }

    /** The road geometry from [p] to [n]: along [p]'s edge to a node, the shortest road path, then along [n]'s edge. */
    private fun geometry(p: Cand, n: Cand): List<DoubleArray> {
        if (p.edge === n.edge) return listOf(point(p), point(n))
        var best = Double.MAX_VALUE
        var bestPath: List<Int> = emptyList()
        for ((s, off) in listOf(p.edge.a to p.t * p.edge.len, p.edge.b to (1 - p.t) * p.edge.len)) {
            val (d, prev) = dijkstraPrev(s, 1500.0)
            for ((e, end) in listOf(n.edge.a to n.t * n.edge.len, n.edge.b to (1 - n.t) * n.edge.len)) {
                val total = off + (d[e] ?: continue) + end
                if (total < best) {
                    best = total
                    bestPath = generateSequence(e) { prev[it] }.toList().reversed()
                }
            }
        }
        return listOf(point(p)) + bestPath.map { nodes[it] } + listOf(point(n))
    }

    /** Roads grey, raw GPS red, matched route along the roads blue (north up, metres). */
    private fun svg(out: File, fixes: List<Fix>, path: List<Cand>) {
        val raw = fixes.map { xy(it.lat, it.lon) }
        val snapped = path.zipWithNext().flatMap { (p, n) -> geometry(p, n) }
        val minX = raw.minOf { it[0] } - 60; val maxX = raw.maxOf { it[0] } + 60
        val minY = raw.minOf { it[1] } - 60; val maxY = raw.maxOf { it[1] } + 60
        val sb = StringBuilder("<svg xmlns='http://www.w3.org/2000/svg' viewBox='$minX ${-maxY} ${maxX - minX} ${maxY - minY}' width='1400' style='background:#fff'>")
        for (e in edges) {
            val a = nodes[e.a]; val b = nodes[e.b]
            sb.append("<line x1='${a[0]}' y1='${-a[1]}' x2='${b[0]}' y2='${-b[1]}' stroke='#bbb' stroke-width='6' stroke-linecap='round'/>")
        }
        fun poly(p: List<DoubleArray>, col: String, w: Double) =
            sb.append("<polyline fill='none' stroke='$col' stroke-width='$w' stroke-opacity='0.8' points='${p.joinToString(" ") { "${it[0]},${-it[1]}" }}'/>")
        poly(raw, "#e22", 1.5)
        poly(snapped, "#16f", 2.5)
        out.writeText(sb.append("</svg>").toString())
    }

    private fun emission(c: Cand, sigma: Double) = -0.5 * (c.dist / sigma) * (c.dist / sigma)

    private fun candidates(f: Fix): List<Cand> {
        val p = xy(f.lat, f.lon)
        val best = HashMap<Edge, Cand>()
        for (e in edges) {
            val a = nodes[e.a]; val b = nodes[e.b]
            val dx = b[0] - a[0]; val dy = b[1] - a[1]
            val t = (((p[0] - a[0]) * dx + (p[1] - a[1]) * dy) / (dx * dx + dy * dy)).coerceIn(0.0, 1.0)
            val d = dist(p, doubleArrayOf(a[0] + t * dx, a[1] + t * dy))
            if (d <= 40) best[e] = Cand(e, t, d)
        }
        return best.values.sortedBy { it.dist }.take(8)
    }

    private val spCache = HashMap<Int, Map<Int, Double>>()

    /** Road distances from both ends of [c]'s edge (to 1.5 km). */
    private fun shortest(c: Cand) = listOf(c.edge.a to c.t * c.edge.len, c.edge.b to (1 - c.t) * c.edge.len)
        .map { (n, off) -> off to spCache.getOrPut(n) { dijkstra(n, 1500.0) } }

    private fun route(p: Cand, n: Cand, sp: List<Pair<Double, Map<Int, Double>>>): Double {
        if (p.edge === n.edge) return abs(p.t - n.t) * p.edge.len
        var best = 5000.0
        for ((off, d) in sp) {
            d[n.edge.a]?.let { best = min(best, off + it + n.t * n.edge.len) }
            d[n.edge.b]?.let { best = min(best, off + it + (1 - n.t) * n.edge.len) }
        }
        return best
    }

    private fun dijkstra(src: Int, limit: Double) = dijkstraPrev(src, limit).first

    /** Road distances from [src] (up to [limit] m) and each node's predecessor on its shortest path. */
    private fun dijkstraPrev(src: Int, limit: Double): Pair<Map<Int, Double>, Map<Int, Int>> {
        val d = HashMap<Int, Double>()
        val prev = HashMap<Int, Int>()
        val q = PriorityQueue<Triple<Double, Int, Int>>(compareBy { it.first })
        q.add(Triple(0.0, src, -1))
        while (q.isNotEmpty()) {
            val (du, u, from) = q.poll()
            if (d.containsKey(u)) continue
            d[u] = du
            if (from >= 0) prev[u] = from
            for (e in adj[u]) {
                val v = if (e.a == u) e.b else e.a
                val nd = du + e.len
                if (nd <= limit && !d.containsKey(v)) q.add(Triple(nd, v, u))
            }
        }
        return d to prev
    }

    private fun dist(a: DoubleArray, b: DoubleArray) = Math.hypot(a[0] - b[0], a[1] - b[1])

    private fun crop(out: File, lat: Double, lon: Double) {
        val url = URL("https://ftp-stud.hs-esslingen.de/pub/Mirrors/download.mapsforge.org/maps/v5/africa/south-africa-and-lesotho.map")
        val c = MapCrop { from, len ->
            val conn = url.openConnection() as HttpURLConnection
            conn.setRequestProperty("Range", "bytes=$from-${from + len - 1}")
            conn.inputStream.use { it.readBytes() }.also { conn.disconnect() }
        }
        val (_, write) = c.plan(c.header(), MapCrop.around(lat, lon, 10.0))
        RandomAccessFile(out, "rw").use { write(it, AtomicLong()) }
    }
}
