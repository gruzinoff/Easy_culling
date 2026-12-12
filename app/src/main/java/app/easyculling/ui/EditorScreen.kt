package app.easyculling.ui

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.RotateRight
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke as DrawStroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.easyculling.app
import app.easyculling.data.Photo
import app.easyculling.edit.Adjust
import app.easyculling.edit.Crop
import app.easyculling.edit.CropGeom
import app.easyculling.edit.EditRenderer
import app.easyculling.edit.EditState
import app.easyculling.edit.EditStore
import app.easyculling.edit.Layer
import app.easyculling.edit.Param
import app.easyculling.edit.Ratio
import app.easyculling.edit.Stroke
import app.easyculling.edit.WandMask
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class EditTool(val label: String) { CROP("Crop"), ADJUST("Adjust"), BRUSH("Brush") }

private const val PREVIEW_MAX = 1600

/** Values are -1…1; exposure is shown as ±2 EV, the rest as ±100. */
private fun paramText(p: Param, v: Float): String =
    if (p == Param.EXPOSURE) "%+.1f EV".format(v * 2f) else "%+d".format((v * 100).roundToInt())

@Composable
fun EditorScreen(
    sid: String,
    photoId: Long,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    val repo = context.app.repo
    val photo = repo.session(sid)?.photos?.firstOrNull { it.id == photoId }
    if (photo == null) {
        LaunchedEffect(Unit) { onDone() }
        return
    }
    val store = remember { EditStore(context) }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val brushPx = with(density) { 60.dp.toPx() } // ≈ a fingertip

    var state by remember { mutableStateOf(store.load(photo.path) ?: EditState()) }
    var tool by remember { mutableStateOf(EditTool.ADJUST) }
    var selectedLayer by remember { mutableIntStateOf(state.layers.firstOrNull()?.id ?: 0) }
    var brushParam by remember { mutableStateOf(Param.EXPOSURE) }
    var erase by remember { mutableStateOf(false) }
    var showMask by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }

    // Source size (upright) and the preview copy.
    var sw by remember { mutableIntStateOf(0) }
    var sh by remember { mutableIntStateOf(0) }
    var orientation by remember { mutableIntStateOf(1) }
    var preview by remember { mutableStateOf<Bitmap?>(null) }
    var processed by remember { mutableStateOf<Bitmap?>(null) }
    var overlay by remember { mutableStateOf<Bitmap?>(null) }
    var renderTick by remember { mutableIntStateOf(0) }
    var controlsVisible by remember { mutableStateOf(true) }
    var adjustParam by remember { mutableStateOf(Param.EXPOSURE) }

    LaunchedEffect(photo.path) {
        withContext(Dispatchers.IO) {
            val (w, h, o) = EditRenderer.sourceInfo(photo.path)
            val p = EditRenderer.decodePreview(photo.path, PREVIEW_MAX)
            withContext(Dispatchers.Main) {
                sw = if (w > 0) w else p.width; sh = if (h > 0) h else p.height
                orientation = o
                preview = p
            }
        }
    }
    val ps = preview?.let { it.width.toFloat() / max(1, sw) } ?: 1f

    // The magic wand was removed; masks come from brush strokes only.
    @Suppress("UNUSED_PARAMETER") fun wand(l: Layer): WandMask? = null

    // View transform: screen = output * scale + offset.
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    // Current stroke being painted (source pixels).
    val live = remember { mutableStateListOf<Float>() }
    var liveVersion by remember { mutableIntStateOf(0) }

    fun stateWithLive(): EditState {
        if (live.isEmpty()) return state
        val pts = live.toFloatArray()
        val radius = (brushPx / 2f) / max(scale, 1e-6f)
        return state.copy(layers = state.layers.map { l ->
            if (l.id == selectedLayer) l.copy(strokes = l.strokes + Stroke(pts, radius, erase)) else l
        })
    }

    // ---- preview rendering (re-runs whenever the edit changes) ----
    LaunchedEffect(preview) {
        val p = preview ?: return@LaunchedEffect
        snapshotFlow { Triple(state, liveVersion, showMask to selectedLayer) }.conflate().collect {
            val s = stateWithLive()
            val out = p.copy(Bitmap.Config.ARGB_8888, true)
            EditRenderer.process(out, s, 0f, 0f, ps, sw, ::wand)
            val ov = if (showMask) {
                s.layers.firstOrNull { it.id == selectedLayer }?.let { l ->
                    withContext(Dispatchers.Default) {
                        val m = EditRenderer.layerMask(l, p.width, p.height, 0f, 0f, ps, sw, wand(l))
                        maskOverlay(m, p.width, p.height)
                    }
                }
            } else null
            processed = out
            overlay = ov
            renderTick++
        }
    }

    val cropMode = tool == EditTool.CROP
    val (frameW, frameH) = CropGeom.frameSize(max(1, sw), max(1, sh), state.crop.rotation)
    val (outW, outH) = if (cropMode) frameW to frameH else CropGeom.outputSize(state.crop, max(1, sw), max(1, sh))

    fun fit() {
        if (canvasSize.width == 0 || outW <= 0) return
        val pad = 8f // the photo uses the whole screen; controls float on top
        val s = min((canvasSize.width - 2 * pad) / outW, (canvasSize.height - 2 * pad) / outH)
        scale = s
        offset = Offset((canvasSize.width - outW * s) / 2f, (canvasSize.height - outH * s) / 2f)
    }
    LaunchedEffect(canvasSize, tool, outW, outH, sw) { fit() }
    val minScale = { min((canvasSize.width - 16f) / max(1, outW), (canvasSize.height - 16f) / max(1, outH)) * 0.9f }
    val maxScale = brushPx * 1.5f // one source pixel ≈ 1.5 brush widths: single pixels can be painted

    fun toOutput(): Matrix = EditRenderer.sourceToOutput(state.crop, max(1, sw), max(1, sh), includeCrop = !cropMode)
    fun viewMatrix(): Matrix = Matrix().apply { postScale(scale, scale); postTranslate(offset.x, offset.y) }
    fun screenToSource(p: Offset): Offset {
        val m = toOutput(); m.postConcat(viewMatrix())
        val inv = Matrix(); m.invert(inv)
        val pts = floatArrayOf(p.x, p.y); inv.mapPoints(pts)
        return Offset(pts[0], pts[1])
    }

    // ---- full-resolution detail when zoomed in beyond the preview ----
    var tile by remember { mutableStateOf<Bitmap?>(null) }
    var tileRect by remember { mutableStateOf<Rect?>(null) }
    var tileRaw by remember { mutableStateOf<Pair<Rect, Bitmap>?>(null) }
    LaunchedEffect(preview) {
        snapshotFlow { listOf(scale, offset, canvasSize, tool, state, liveVersion, showMask, selectedLayer) }.conflate().collect {
            if (preview == null || cropMode || scale <= ps * 1.3f || canvasSize.width == 0) {
                tile = null; tileRect = null; return@collect
            }
            delay(60)
            val screen = RectF(0f, 0f, canvasSize.width.toFloat(), canvasSize.height.toFloat())
            val inv = Matrix(); viewMatrix().invert(inv); val outRect = RectF(screen); inv.mapRect(outRect)
            val r = EditRenderer.outputRectToSource(outRect, toOutput(), sw, sh) ?: return@collect
            var sample = 1
            while (sample * 2 <= floor(1f / scale)) sample *= 2
            val rawBmp: Bitmap = tileRaw?.takeIf { it.first == r }?.second
                ?: withContext(Dispatchers.IO) { EditRenderer.decodeRegion(photo.path, r, sample, orientation, sw, sh) }
                    ?.also { tileRaw = r to it }
                ?: return@collect
            val bmp = rawBmp.copy(Bitmap.Config.ARGB_8888, true)
            val ts = bmp.width.toFloat() / r.width()
            EditRenderer.process(bmp, stateWithLive(), r.left.toFloat(), r.top.toFloat(), ts, sw, ::wand)
            if (showMask) {
                stateWithLive().layers.firstOrNull { it.id == selectedLayer }?.let { l ->
                    val m = EditRenderer.layerMask(l, bmp.width, bmp.height, r.left.toFloat(), r.top.toFloat(), ts, sw, wand(l))
                    val ov = maskOverlay(m, bmp.width, bmp.height)
                    android.graphics.Canvas(bmp).drawBitmap(ov, 0f, 0f, null)
                }
            }
            tile = bmp; tileRect = r
        }
    }

    fun persist() = store.save(photo.path, state)
    fun close() { persist(); onDone() }
    BackHandler(enabled = !saving) { close() }

    fun currentLayer(): Layer? = state.layers.firstOrNull { it.id == selectedLayer }
    fun updateLayer(f: (Layer) -> Layer) {
        state = state.copy(layers = state.layers.map { if (it.id == selectedLayer) f(it) else it })
    }
    fun ensureLayer() {
        if (currentLayer() == null) {
            val id = (state.layers.maxOfOrNull { it.id } ?: 0) + 1
            state = state.copy(layers = state.layers + Layer(id))
            selectedLayer = id
        }
    }
    val currentState by rememberUpdatedState(state)

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // ---- image (whole screen) ----
        Box(
            Modifier
                .fillMaxSize()
                .onSizeChanged { canvasSize = it },
        ) {
            val p = processed
            if (p == null) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            } else {
                var cursor by remember { mutableStateOf<Offset?>(null) }
                Canvas(
                    Modifier
                        .fillMaxSize()
                        .pointerInput(tool, sw, sh, preview, frameW, frameH, outW, outH) {
                            if (tool == EditTool.CROP) {
                                cropGestures(
                                    getCrop = { currentState.crop },
                                    setCrop = { c -> state = state.copy(crop = c) },
                                    frame = { frameW to frameH },
                                    view = { scale to offset },
                                    handleRadius = with(density) { 32.dp.toPx() },
                                    onTap = { controlsVisible = !controlsVisible },
                                )
                            } else {
                                awaitEachGesture {
                                    val down = awaitFirstDown()
                                    val painting = tool == EditTool.BRUSH
                                    var transforming = false
                                    var moved = 0f
                                    if (painting) {
                                        ensureLayer()
                                        live.clear()
                                        val s = screenToSource(down.position)
                                        live.add(s.x); live.add(s.y); liveVersion++
                                        cursor = down.position
                                    }
                                    do {
                                        val ev = awaitPointerEvent()
                                        val pressed = ev.changes.count { it.pressed }
                                        if (pressed >= 2) {
                                            if (!transforming && live.isNotEmpty()) { live.clear(); liveVersion++ }
                                            transforming = true
                                            cursor = null
                                            val zoom = ev.calculateZoom()
                                            val pan = ev.calculatePan()
                                            val c = ev.calculateCentroid()
                                            val ns = (scale * zoom).coerceIn(minScale(), maxScale)
                                            val f = ns / scale
                                            offset = Offset(c.x - (c.x - offset.x) * f + pan.x, c.y - (c.y - offset.y) * f + pan.y)
                                            scale = ns
                                        } else if (pressed == 1 && !transforming) {
                                            val ch = ev.changes.first { it.pressed }
                                            if (painting) {
                                                val s = screenToSource(ch.position)
                                                live.add(s.x); live.add(s.y); liveVersion++
                                                cursor = ch.position
                                            } else {
                                                val d = ch.position - ch.previousPosition
                                                moved += d.getDistance()
                                                offset += d
                                            }
                                        }
                                        ev.changes.forEach { it.consume() }
                                    } while (ev.changes.any { it.pressed })
                                    cursor = null
                                    if (tool == EditTool.ADJUST && !transforming && moved < viewConfiguration.touchSlop) {
                                        controlsVisible = !controlsVisible // tap: hide/show the controls
                                    }
                                    if (painting && live.isNotEmpty() && !transforming) {
                                        val pts = live.toFloatArray()
                                        val radius = (brushPx / 2f) / scale
                                        updateLayer { it.copy(strokes = it.strokes + Stroke(pts, radius, erase)) }
                                        live.clear(); liveVersion++
                                    }
                                }
                            }
                        },
                ) {
                    val tick = renderTick // redraw after each render
                    drawIntoCanvas { canvas ->
                        val nc = canvas.nativeCanvas
                        val toOut = toOutput()
                        val view = viewMatrix()
                        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                        nc.save()
                        if (!cropMode) {
                            val clip = RectF(0f, 0f, outW.toFloat(), outH.toFloat()); view.mapRect(clip); nc.clipRect(clip)
                        }
                        val m = Matrix().apply { setScale(1f / ps, 1f / ps); postConcat(toOut); postConcat(view) }
                        nc.drawBitmap(p, m, paint)
                        overlay?.let { nc.drawBitmap(it, m, null) }
                        val t = tile; val tr = tileRect
                        if (t != null && tr != null) {
                            val ts = t.width.toFloat() / tr.width()
                            val tm = Matrix().apply {
                                setScale(1f / ts, 1f / ts); postTranslate(tr.left.toFloat(), tr.top.toFloat())
                                postConcat(toOut); postConcat(view)
                            }
                            nc.drawBitmap(t, tm, if (scale > 3f) null else paint) // crisp pixels when zoomed in
                        }
                        nc.restore()
                    }
                    if (cropMode) drawCropOverlay(state.crop, frameW, frameH, scale, offset)
                    cursor?.let { drawCircle(Color.White, brushPx / 2f, it, style = DrawStroke(2f)) }
                }
            }
            if (saving) {
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.5f)), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Text("Saving at full resolution…", color = Color.White, modifier = Modifier.padding(top = 12.dp))
                    }
                }
            }
                }
        // ---- top bar, floating over the photo ----
        Row(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().background(OverlayBg).statusBarsPadding().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { close() }, enabled = !saving) { Icon(Icons.Filled.Close, "Close", tint = Color.White) }
            Text("Edit", color = Color.White, fontSize = 17.sp, modifier = Modifier.weight(1f))
            TextButton(enabled = !saving && preview != null, onClick = {
                persist()
                saving = true
                scope.launch {
                    val r = runCatching { EditRenderer.export(context, photo, currentState, ::wand) }
                    saving = false
                    r.onSuccess { f ->
                        store.clear(photo.path)
                        repo.addEditedCopy(sid, photo, f.path, f.name)
                        Toast.makeText(context, "Saved ${f.name}", Toast.LENGTH_LONG).show()
                        onDone()
                    }.onFailure { e ->
                        Toast.makeText(
                            context,
                            if (e is OutOfMemoryError) "Not enough memory to save this photo" else "Save failed: ${e.message}",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }) { Text("Save") }
        }

        // ---- tool panel, floating over the photo (hidden by a tap in Adjust/Crop) ----
        if (controlsVisible || tool == EditTool.BRUSH) Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(OverlayBg).navigationBarsPadding(),
        ) {
            when (tool) {
                EditTool.CROP -> CropPanel(
                    crop = state.crop,
                    onCrop = { c -> state = state.copy(crop = c) },
                    frame = { r -> CropGeom.frameSize(sw, sh, r) },
                )
                EditTool.ADJUST -> AdjustPanel(state.global, adjustParam, { adjustParam = it }) { a -> state = state.copy(global = a) }
                EditTool.BRUSH -> LayerPanel(
                    layers = state.layers,
                    selected = selectedLayer,
                    param = brushParam,
                    erase = erase,
                    showMask = showMask,
                    onSelect = { selectedLayer = it },
                    onAddLayer = {
                        val id = (state.layers.maxOfOrNull { it.id } ?: 0) + 1
                        state = state.copy(layers = state.layers + Layer(id))
                        selectedLayer = id
                    },
                    onDeleteLayer = {
                        state = state.copy(layers = state.layers.filter { it.id != selectedLayer })
                        selectedLayer = state.layers.lastOrNull()?.id ?: 0
                    },
                    onParam = { brushParam = it },
                    onValue = { v -> ensureLayer(); updateLayer { it.copy(adjust = it.adjust.with(brushParam, v)) } },
                    onErase = { erase = it },
                    onShowMask = { showMask = it },
                    onUndo = { updateLayer { l -> l.copy(strokes = l.strokes.dropLast(1)) } },
                )
            }
            Row(Modifier.fillMaxWidth().padding(4.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                EditTool.entries.forEach { t ->
                    TextButton(onClick = { tool = t }) {
                        Text(t.label, color = if (t == tool) Accent else Color.White)
                    }
                }
            }
        }
    }
}

private fun maskOverlay(m: ByteArray, w: Int, h: Int): Bitmap {
    val px = IntArray(w * h) { i -> ((m[i].toInt() and 0xFF) * 115 / 255 shl 24) or 0xFF3030 }
    return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
}

// ---------------------------------------------------------------------------------------------
// Crop tool
// ---------------------------------------------------------------------------------------------

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawCropOverlay(c: Crop, fw: Int, fh: Int, scale: Float, off: Offset) {
    val l = off.x + c.left * fw * scale; val t = off.y + c.top * fh * scale
    val r = off.x + c.right * fw * scale; val b = off.y + c.bottom * fh * scale
    val dim = Color.Black.copy(alpha = 0.6f)
    drawRect(dim, Offset.Zero, androidx.compose.ui.geometry.Size(size.width, t))
    drawRect(dim, Offset(0f, b), androidx.compose.ui.geometry.Size(size.width, size.height - b))
    drawRect(dim, Offset(0f, t), androidx.compose.ui.geometry.Size(l, b - t))
    drawRect(dim, Offset(r, t), androidx.compose.ui.geometry.Size(size.width - r, b - t))
    drawRect(Color.White, Offset(l, t), androidx.compose.ui.geometry.Size(r - l, b - t), style = DrawStroke(2.dp.toPx()))
    // thirds
    for (k in 1..2) {
        val x = l + (r - l) * k / 3f; val y = t + (b - t) * k / 3f
        drawLine(Color.White.copy(alpha = 0.4f), Offset(x, t), Offset(x, b))
        drawLine(Color.White.copy(alpha = 0.4f), Offset(l, y), Offset(r, y))
    }
    val hs = 14.dp.toPx()
    listOf(Offset(l, t), Offset(r, t), Offset(l, b), Offset(r, b)).forEach { drawCircle(Color.White, hs / 2, it) }
}

private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.cropGestures(
    getCrop: () -> Crop,
    setCrop: (Crop) -> Unit,
    frame: () -> Pair<Int, Int>,
    view: () -> Pair<Float, Offset>,
    handleRadius: Float,
    onTap: () -> Unit,
) {
    awaitEachGesture {
        val down = awaitFirstDown()
        val (fw, fh) = frame()
        val (s, off) = view()
        val c0 = getCrop()
        fun toFrame(p: Offset) = Offset((p.x - off.x) / (s * fw), (p.y - off.y) / (s * fh)) // normalized
        val corners = listOf(c0.left to c0.top, c0.right to c0.top, c0.left to c0.bottom, c0.right to c0.bottom)
        val hit = corners.indexOfFirst { (x, y) ->
            val sx = off.x + x * fw * s; val sy = off.y + y * fh * s
            (Offset(sx, sy) - down.position).getDistance() <= handleRadius
        }
        val start = toFrame(down.position)
        val inside = start.x in c0.left..c0.right && start.y in c0.top..c0.bottom
        val aspect = CropGeom.aspect(c0, fw, fh)
        var travelled = 0f
        if (hit < 0 && !inside) {
            // Outside the frame: only a tap matters (hide/show controls).
            do {
                val ev = awaitPointerEvent()
                val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                travelled += (ch.position - ch.previousPosition).getDistance()
            } while (ev.changes.any { it.pressed })
            if (travelled < viewConfiguration.touchSlop) onTap()
            return@awaitEachGesture
        }
        do {
            val ev = awaitPointerEvent()
            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
            val p = toFrame(ch.position)
            val c = getCrop()
            val next = if (hit >= 0) {
                // Opposite corner stays; the dragged corner follows the finger (keeping the ratio).
                val ax = if (hit == 0 || hit == 2) c.right else c.left
                val ay = if (hit == 0 || hit == 1) c.bottom else c.top
                var w = abs(p.x - ax) * fw; var h = abs(p.y - ay) * fh
                if (aspect != null) { if (w / h > aspect) w = h * aspect else h = w / aspect }
                w = max(w, fw * 0.05f); h = max(h, fh * 0.05f)
                val nx = if (hit == 0 || hit == 2) ax - w / fw else ax + w / fw
                val ny = if (hit == 0 || hit == 1) ay - h / fh else ay + h / fh
                val cand = c.copy(left = min(ax, nx), right = max(ax, nx), top = min(ay, ny), bottom = max(ay, ny))
                if (cand.left >= 0 && cand.top >= 0 && cand.right <= 1 && cand.bottom <= 1) CropGeom.fitInside(cand, fw, fh) else c
            } else {
                val prev = toFrame(ch.previousPosition)
                var dx = p.x - prev.x; var dy = p.y - prev.y
                dx = dx.coerceIn(-c.left, 1 - c.right); dy = dy.coerceIn(-c.top, 1 - c.bottom)
                val cand = c.copy(left = c.left + dx, right = c.right + dx, top = c.top + dy, bottom = c.bottom + dy)
                if (CropGeom.fitInside(cand, fw, fh) == cand) cand else c
            }
            travelled += (ch.position - ch.previousPosition).getDistance()
            if (travelled >= viewConfiguration.touchSlop) setCrop(next)
            ch.consume()
        } while (ev.changes.any { it.pressed })
        if (travelled < viewConfiguration.touchSlop) onTap()
    }
}

@Composable
private fun CropPanel(crop: Crop, onCrop: (Crop) -> Unit, frame: (Int) -> Pair<Int, Int>) {
    fun reset(c: Crop) { val (fw, fh) = frame(c.rotation); onCrop(CropGeom.reset(c, fw, fh)) }
    Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Ratio.entries.forEach { r ->
                FilterChip(selected = crop.ratio == r, onClick = { reset(crop.copy(ratio = r)) }, label = { Text(r.label) })
            }
            IconButton(onClick = { reset(crop.copy(flipped = !crop.flipped)) }, enabled = crop.ratio != Ratio.FREE) {
                Icon(Icons.Outlined.SwapHoriz, "Portrait / landscape", tint = Color.White)
            }
            IconButton(onClick = { reset(crop.copy(rotation = (crop.rotation + 90) % 360)) }) {
                Icon(Icons.Outlined.RotateRight, "Rotate 90°", tint = Color.White)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Straighten", color = Color.White, fontSize = 13.sp, modifier = Modifier.width(80.dp))
            Slider(
                value = crop.straighten,
                onValueChange = { v ->
                    val (fw, fh) = frame(crop.rotation)
                    // Keep the crop as large as possible inside the turned photo.
                    onCrop(CropGeom.reset(crop.copy(straighten = (v * 2).roundToInt() / 2f), fw, fh))
                },
                valueRange = -45f..45f,
                modifier = Modifier.weight(1f),
            )
            Text("%+.1f°".format(crop.straighten), color = Color.White, fontSize = 13.sp, modifier = Modifier.width(52.dp).clickable {
                val (fw, fh) = frame(crop.rotation); onCrop(CropGeom.reset(crop.copy(straighten = 0f), fw, fh))
            })
        }
    }
}

val OverlayBg = Color.Black.copy(alpha = 0.5f)

/**
 * One parameter at a time: "[↕] Exposure ───●─── +0.4 EV". Tapping the name unfolds the list of
 * parameters (with their values; changed ones highlighted); picking one folds it back.
 */
@Composable
private fun ParamPicker(values: Adjust, param: Param, onParam: (Param) -> Unit, onValue: (Float) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column {
        if (open) {
            Column(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
                Param.entries.forEach { p ->
                    val v = values[p]
                    val changed = abs(v) > 1e-4f
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { onParam(p); open = false }
                            .background(if (p == param) Color.White.copy(alpha = 0.12f) else Color.Transparent)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            p.label, color = if (changed) Accent else Color.White, fontSize = 15.sp,
                            modifier = Modifier.weight(1f),
                        )
                        Text(paramText(p, v), color = if (changed) Accent else Color.LightGray, fontSize = 13.sp)
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.clickable { open = !open }.padding(horizontal = 4.dp, vertical = 8.dp).width(120.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.UnfoldMore, "Choose parameter", tint = Color.White, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(4.dp))
                Text(param.label, color = Color.White, fontSize = 15.sp)
            }
            Slider(value = values[param], onValueChange = onValue, valueRange = -1f..1f, modifier = Modifier.weight(1f))
            Text(
                paramText(param, values[param]), color = Color.White, fontSize = 12.sp,
                modifier = Modifier.width(64.dp).padding(start = 6.dp).clickable { onValue(0f) },
            )
        }
    }
}

@Composable
private fun AdjustPanel(a: Adjust, param: Param, onParam: (Param) -> Unit, onChange: (Adjust) -> Unit) {
    Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
        ParamPicker(a, param, onParam) { v -> onChange(a.with(param, v)) }
    }
}

@Composable
private fun LayerPanel(
    layers: List<Layer>, selected: Int, param: Param, erase: Boolean, showMask: Boolean,
    onSelect: (Int) -> Unit, onAddLayer: () -> Unit, onDeleteLayer: () -> Unit, onParam: (Param) -> Unit,
    onValue: (Float) -> Unit, onErase: (Boolean) -> Unit, onShowMask: (Boolean) -> Unit, onUndo: () -> Unit,
) {
    val layer = layers.firstOrNull { it.id == selected }
    Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            layers.forEachIndexed { i, l ->
                FilterChip(selected = l.id == selected, onClick = { onSelect(l.id) }, label = { Text("Area ${i + 1}") })
            }
            IconButton(onClick = onAddLayer) { Icon(Icons.Filled.Add, "New area", tint = Color.White) }
            if (layer != null) IconButton(onClick = onDeleteLayer) { Icon(Icons.Outlined.DeleteOutline, "Delete area", tint = Color.White) }
        }
        ParamPicker(layer?.adjust ?: Adjust(), param, onParam, onValue)
        Row(verticalAlignment = Alignment.CenterVertically) {
            FilterChip(selected = !erase, onClick = { onErase(false) }, label = { Text("Paint") })
            Spacer(Modifier.width(6.dp))
            FilterChip(selected = erase, onClick = { onErase(true) }, label = { Text("Erase") })
            Spacer(Modifier.weight(1f))
            Text("Mask", color = Color.White, fontSize = 13.sp)
            Switch(checked = showMask, onCheckedChange = onShowMask)
            IconButton(onClick = onUndo, enabled = layer != null) { Icon(Icons.AutoMirrored.Filled.Undo, "Undo", tint = Color.White) }
        }
    }
}
