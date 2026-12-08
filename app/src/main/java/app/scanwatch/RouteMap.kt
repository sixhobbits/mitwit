package app.scanwatch

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.view.MotionEvent
import org.mapsforge.core.graphics.Cap
import org.mapsforge.core.graphics.Join
import org.mapsforge.core.graphics.Style
import org.mapsforge.core.model.BoundingBox
import org.mapsforge.core.model.Dimension
import org.mapsforge.core.model.LatLong
import org.mapsforge.core.model.MapPosition
import org.mapsforge.core.util.LatLongUtils
import org.mapsforge.map.android.graphics.AndroidGraphicFactory
import org.mapsforge.map.android.util.AndroidUtil
import org.mapsforge.map.android.view.MapView
import org.mapsforge.map.layer.overlay.Polyline
import org.mapsforge.map.layer.renderer.TileRendererLayer
import org.mapsforge.map.reader.MapFile
import org.mapsforge.map.rendertheme.internal.MapsforgeThemes
import java.io.File

/**
 * Offline map of a run. Streets come from a Mapsforge .map file the user imported
 * ([mapFile]); without one, only the route is drawn. Nothing is fetched over the network.
 * The route is coloured by pace: green fastest, through yellow, to red slowest.
 */
@SuppressLint("ViewConstructor")
class RouteMap(ctx: Context, stats: RunStats, mapFile: File?) : MapView(ctx) {
    private var bounds: BoundingBox? = null

    init {
        AndroidGraphicFactory.createInstance(ctx.applicationContext)
        isClickable = true
        setBuiltInZoomControls(false)
        mapScaleBar.isVisible = true
        model.displayModel.backgroundColor = Pal.CARD
        if (mapFile != null && mapFile.exists()) {
            val cache = AndroidUtil.createTileCache(ctx, "routemap", model.displayModel.tileSize, 1f, model.frameBufferModel.overdrawFactor)
            layerManager.layers.add(TileRendererLayer(cache, MapFile(mapFile), model.mapViewPosition, AndroidGraphicFactory.INSTANCE).apply {
                setXmlRenderTheme(MapsforgeThemes.DEFAULT)
            })
        }
        addRoute(stats)
    }

    private fun addRoute(stats: RunStats) {
        val moving = stats.segs.filter { it.moving }
        if (moving.isEmpty()) return
        val speeds = moving.map { it.speed }.sorted()
        val slow = speeds[speeds.size / 10]
        val fast = speeds[speeds.size * 9 / 10]
        var line: Polyline? = null
        var bucket = -1
        for (s in stats.segs) {
            val b = if (!s.moving) -1 else (((s.speed - slow) / (fast - slow).coerceAtLeast(0.01)) * (COLORS.size - 1))
                .toInt().coerceIn(0, COLORS.size - 1)
            if (b != bucket || line == null) {
                line = Polyline(paint(if (b < 0) Pal.SUB else COLORS[b]), AndroidGraphicFactory.INSTANCE)
                    .also { layerManager.layers.add(it); it.addPoint(LatLong(s.lat0, s.lon0)) }
                bucket = b
            }
            line.addPoint(LatLong(s.lat1, s.lon1))
        }
        val all = stats.segs.flatMap { listOf(LatLong(it.lat0, it.lon0), LatLong(it.lat1, it.lon1)) }
        bounds = BoundingBox(all)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val b = bounds ?: return
        if (w == 0 || h == 0) return
        val pad = context.dp(24) * 2
        val zoom = LatLongUtils.zoomForBounds(Dimension(w - pad, h - pad), b, model.displayModel.tileSize)
        model.mapViewPosition.mapPosition = MapPosition(b.centerPoint, zoom.coerceAtMost(18).toByte())
    }

    /** Lets the map pan and zoom inside the scrolling page. */
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
        return super.onTouchEvent(event)
    }

    private fun paint(color: Int) = AndroidGraphicFactory.INSTANCE.createPaint().apply {
        setColor(color)
        setStrokeWidth(context.dpf(5))
        setStyle(Style.STROKE)
        setStrokeCap(Cap.ROUND)
        setStrokeJoin(Join.ROUND)
    }

    companion object {
        private val COLORS = listOf("#EF4444", "#F97316", "#FACC15", "#84CC16", "#22C55E").map(Color::parseColor)
    }
}
