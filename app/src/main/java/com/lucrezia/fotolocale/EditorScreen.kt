@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.lucrezia.fotolocale

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.RotateRight
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

enum class EditorTab(val label: String) {
    ADJUST("Adjust"), FILTERS("Filters"), MARKUP("Markup"), CROP("Crop")
}

private val DEFAULT_CROP = listOf(0.05f, 0.05f, 0.95f, 0.95f)

/** Pen thickness as a fraction of the image's shorter side. */
private const val MIN_PEN = 0.002f
private const val MAX_PEN = 0.05f
private const val DEFAULT_PEN = 0.008f

private val PEN_PRESETS = listOf(
    0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFFE53935.toInt(), 0xFFFB8C00.toInt(),
    0xFFFDD835.toInt(), 0xFF43A047.toInt(), 0xFF1E88E5.toInt(), 0xFF8E24AA.toInt()
)

/** Full hue sweep, closed at both ends so the wheel has no visible seam. */
private val HUE_RING: List<Color> = (0..12).map { i ->
    Color(android.graphics.Color.HSVToColor(floatArrayOf(i * 30f, 1f, 1f)))
}

private fun hsvColor(h: Float, s: Float, v: Float): Int =
    android.graphics.Color.HSVToColor(floatArrayOf(h, s, v))

/**
 * Hue from the angle around the wheel, saturation from the distance out from
 * its center. Angles run clockwise from three o'clock to match the sweep
 * gradient the wheel is painted with.
 */
private fun hueSatAt(pos: Offset, w: Float, h: Float): Pair<Float, Float> {
    val cx = w / 2f
    val cy = h / 2f
    val radius = minOf(cx, cy).coerceAtLeast(1f)
    val dx = pos.x - cx
    val dy = pos.y - cy
    val deg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
    return ((deg + 360f) % 360f) to (hypot(dx, dy) / radius).coerceIn(0f, 1f)
}

fun composeColorMatrix(p: ColorParams): ColorMatrix = ColorMatrix(buildColorMatrix(p).array)

@Composable
fun EditorScreen(
    vm: AppViewModel,
    actions: AppActions,
    mediaId: Long,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val item = remember(vm.media, vm.vaultMedia, vm.externalItem) { vm.findItem(mediaId) }
    if (item == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    // Opened from another app: the file is reachable through the sender's uri
    // grant, but that grant is usually read-only, so overwriting may fail.
    val isExternal = item.id == EXTERNAL_ITEM_ID

    var original by remember { mutableStateOf<Bitmap?>(null) }
    var base by remember { mutableStateOf<Bitmap?>(null) }
    val ops = remember { mutableStateListOf<EditOp>() }
    var params by remember { mutableStateOf(ColorParams()) }
    var tab by remember { mutableStateOf(EditorTab.ADJUST) }
    var crop by remember { mutableStateOf(DEFAULT_CROP) }
    var saving by remember { mutableStateOf(false) }

    // Markup. Strokes sit above the color adjustments, exactly as they do on
    // screen, so the pen keeps the color it was drawn with no matter what the
    // sliders and filters are set to afterwards.
    val strokes = remember { mutableStateListOf<MarkStroke>() }
    var penColor by remember { mutableIntStateOf(PEN_PRESETS[2]) }
    var penWidth by remember { mutableFloatStateOf(DEFAULT_PEN) }
    var wheelOpen by remember { mutableStateOf(false) }
    var wheelHue by remember { mutableFloatStateOf(0f) }
    var wheelSat by remember { mutableFloatStateOf(1f) }
    var wheelVal by remember { mutableFloatStateOf(1f) }

    LaunchedEffect(item.id) {
        val b = loadBitmap(context, item.uri, 2048)
        original = b
        base = b
    }

    // Rotating and cropping move the image out from under any existing
    // strokes, so the strokes are carried through the same transform. Their
    // coordinates are normalized, which leaves them pinned to the part of the
    // picture they were drawn on rather than to the frame.
    fun rotate() {
        base?.let {
            base = rotate90(it)
            ops.add(EditOp.Rotate90)
            if (strokes.isNotEmpty()) {
                val turned = strokes.map { s -> s.rotated90() }
                strokes.clear()
                strokes.addAll(turned)
            }
        }
    }

    fun applyCrop() {
        base?.let { b ->
            val rect = crop
            val cut = cropNormalized(b, rect)
            if (strokes.isNotEmpty()) {
                // The pen keeps its absolute thickness: a tighter crop means a
                // larger fraction of a now shorter side.
                val scale = minOf(b.width, b.height).toFloat() /
                        minOf(cut.width, cut.height).toFloat().coerceAtLeast(1f)
                val moved = strokes.map { s -> s.cropped(rect, scale) }
                strokes.clear()
                strokes.addAll(moved)
            }
            base = cut
            ops.add(EditOp.Crop(rect[0], rect[1], rect[2], rect[3]))
            crop = DEFAULT_CROP
            tab = EditorTab.ADJUST
        }
    }

    fun resetAll() {
        base = original
        ops.clear()
        params = ColorParams()
        crop = DEFAULT_CROP
        strokes.clear()
    }

    // Order matters and mirrors the preview: geometry, then color, then the
    // pen on top. Painting the strokes before the color filter would push
    // them through it and change the ink.
    suspend fun renderFull(): Bitmap? = withContext(Dispatchers.Default) {
        val full = loadBitmapFull(context, item.uri) ?: return@withContext null
        drawStrokes(applyColor(applyOps(full, ops.toList()), params), strokes.toList())
    }

    fun saveCopy() {
        scope.launch {
            saving = true
            val bmp = renderFull()
            if (bmp == null) {
                saving = false
                actions.toast("Save failed")
                return@launch
            }
            if (item.isPrivate) {
                // A copy of a hidden item stays hidden, in the same album.
                vm.addVaultCopy(item, bmp) { ok ->
                    saving = false
                    actions.toast(if (ok) "Copy saved in the hidden album" else "Save failed")
                    if (ok) onBack()
                }
            } else {
                val ok = withContext(Dispatchers.IO) { saveAsCopy(context, bmp, item.name) }
                saving = false
                actions.toast(if (ok) "Saved copy to Pictures/Fotolocale" else "Save failed")
                if (ok) {
                    vm.rescan()
                    onBack()
                }
            }
        }
    }

    fun saveOverwrite() {
        scope.launch {
            saving = true
            val bmp = renderFull()
            if (bmp == null) {
                saving = false
                actions.toast("Save failed")
                return@launch
            }
            if (item.isPrivate) {
                // The app owns vault files: direct write, no system dialog.
                val ok = withContext(Dispatchers.IO) { Vault.writePrivate(item, bmp) }
                saving = false
                actions.toast(if (ok) "Original overwritten" else "Overwrite failed")
                if (ok) {
                    evictImageCaches(context, item.uri)
                    onBack()
                }
            } else {
                saving = false
                actions.requestWrite(listOf(item.uri)) { granted ->
                    if (!granted) {
                        actions.toast("Overwrite cancelled")
                    } else {
                        scope.launch {
                            saving = true
                            val ok = withContext(Dispatchers.IO) {
                                overwrite(context, item.uri, bmp, item.mime)
                            }
                            if (ok) {
                                saving = false
                                actions.toast("Original overwritten")
                                vm.rescan()
                                onBack()
                            } else if (isExternal) {
                                // A plain ACTION_VIEW hands over read access
                                // only. Rather than lose the edit, keep it
                                // somewhere visible and say where it went.
                                val copied = withContext(Dispatchers.IO) {
                                    saveAsCopy(context, bmp, item.name)
                                }
                                saving = false
                                actions.toast(
                                    if (copied) "File is read-only; copy saved to Pictures/Fotolocale"
                                    else "Overwrite failed"
                                )
                                if (copied) {
                                    vm.rescan()
                                    onBack()
                                }
                            } else {
                                saving = false
                                actions.toast("Overwrite failed")
                            }
                        }
                    }
                }
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        Scaffold(topBar = {
            TopAppBar(
                title = { Text("Edit") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Discard and go back")
                    }
                },
                actions = {
                    IconButton(onClick = { rotate() }, enabled = base != null && !saving) {
                        Icon(Icons.Default.RotateRight, "Rotate 90\u00B0")
                    }
                    TextButton(onClick = { resetAll() }, enabled = !saving) { Text("Reset") }
                    var saveMenu by remember { mutableStateOf(false) }
                    IconButton(onClick = { saveMenu = true }, enabled = base != null && !saving) {
                        Icon(Icons.Default.Check, "Save")
                    }
                    DropdownMenu(expanded = saveMenu, onDismissRequest = { saveMenu = false }) {
                        DropdownMenuItem(
                            text = { Text("Save as copy") },
                            onClick = { saveMenu = false; saveCopy() }
                        )
                        DropdownMenuItem(
                            text = { Text("Overwrite original") },
                            onClick = { saveMenu = false; saveOverwrite() }
                        )
                    }
                }
            )
        }) { pad ->
            Column(Modifier.padding(pad).fillMaxSize()) {
                Box(
                    Modifier.weight(1f).fillMaxWidth().background(Color.Black),
                    contentAlignment = Alignment.Center
                ) {
                    val b = base
                    if (b == null) {
                        CircularProgressIndicator()
                    } else {
                        Box(Modifier.aspectRatio(b.width.toFloat() / b.height.toFloat())) {
                            Image(
                                bitmap = b.asImageBitmap(),
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.FillBounds,
                                colorFilter = ColorFilter.colorMatrix(composeColorMatrix(params))
                            )
                            // Strokes stay visible on every tab, since they
                            // are part of the picture now, but only take
                            // input while the markup tab is open.
                            MarkupOverlay(
                                strokes = strokes,
                                drawing = tab == EditorTab.MARKUP,
                                penColor = penColor,
                                penWidth = penWidth,
                                onStroke = { strokes.add(it) }
                            )
                            if (tab == EditorTab.CROP) {
                                CropOverlay(rect = crop, onChange = { crop = it })
                            }
                        }
                    }
                }

                TabRow(selectedTabIndex = tab.ordinal) {
                    EditorTab.entries.forEach { t ->
                        Tab(
                            selected = tab == t,
                            onClick = { tab = t },
                            text = { Text(t.label) }
                        )
                    }
                }

                when (tab) {
                    EditorTab.ADJUST -> Column(
                        Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        LabeledSlider("Brightness", params.brightness, -100f..100f) {
                            params = params.copy(brightness = it)
                        }
                        LabeledSlider("Contrast", params.contrast, 0.5f..1.6f) {
                            params = params.copy(contrast = it)
                        }
                        LabeledSlider("Saturation", params.saturation, 0f..2f) {
                            params = params.copy(saturation = it)
                        }
                    }
                    EditorTab.FILTERS -> LazyRow(
                        contentPadding = PaddingValues(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(FilterType.entries.toList()) { f ->
                            FilterChip(
                                selected = params.filter == f,
                                onClick = { params = params.copy(filter = f) },
                                label = { Text(f.label) }
                            )
                        }
                    }
                    EditorTab.MARKUP -> MarkupControls(
                        penColor = penColor,
                        penWidth = penWidth,
                        wheelOpen = wheelOpen,
                        hue = wheelHue,
                        sat = wheelSat,
                        value = wheelVal,
                        canUndo = strokes.isNotEmpty(),
                        onWidth = { penWidth = it },
                        onPreset = { penColor = it; wheelOpen = false },
                        onToggleWheel = { wheelOpen = !wheelOpen },
                        onCloseWheel = { wheelOpen = false },
                        onWheel = { h, s, v ->
                            wheelHue = h
                            wheelSat = s
                            wheelVal = v
                            penColor = hsvColor(h, s, v)
                        },
                        onUndo = { if (strokes.isNotEmpty()) strokes.removeAt(strokes.size - 1) },
                        onClear = { strokes.clear() }
                    )
                    EditorTab.CROP -> Row(
                        Modifier.fillMaxWidth().padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedButton(onClick = { crop = DEFAULT_CROP }) { Text("Reset frame") }
                        Spacer(Modifier.weight(1f))
                        Button(onClick = { applyCrop() }, enabled = base != null) {
                            Text("Apply crop")
                        }
                    }
                }
            }
        }

        if (saving) {
            Box(
                Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.5f)),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
        }
    }
}

@Composable
fun LabeledSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit
) {
    Column {
        Row {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(
                String.format(Locale.US, "%.2f", value),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
            )
        }
        Slider(value = value, onValueChange = onChange, valueRange = range)
    }
}

/**
 * The drawing surface. It sits exactly on the displayed image, so a touch
 * position divided by the surface size is the same normalized coordinate the
 * stroke is stored in and later replayed at full resolution.
 *
 * Painting goes through the shared native-canvas renderer, which means the
 * line under the finger is drawn by the same code that writes the saved file.
 */
@Composable
private fun MarkupOverlay(
    strokes: List<MarkStroke>,
    drawing: Boolean,
    penColor: Int,
    penWidth: Float,
    onStroke: (MarkStroke) -> Unit
) {
    val live = remember { mutableStateListOf<Pt>() }
    val colorNow = rememberUpdatedState(penColor)
    val widthNow = rememberUpdatedState(penWidth)
    val emit = rememberUpdatedState(onStroke)

    Canvas(
        Modifier
            .fillMaxSize()
            .then(
                if (!drawing) Modifier else Modifier.pointerInput(Unit) {
                    // One gesture loop rather than a drag detector plus a tap
                    // detector: the two would both claim the same finger, and
                    // a stroke would end by dropping a stray dot where it was
                    // lifted. This also starts the line on touch-down instead
                    // of after the drag slop, so the first centimetre of a
                    // stroke is not swallowed.
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        live.clear()
                        live.add(Pt(down.position.x / size.width, down.position.y / size.height))
                        val finger = down.id
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == finger } ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            if (change.positionChanged()) {
                                // Samples closer together than this are finger
                                // tremor, not intent; dropping them keeps the
                                // curve clean and the point list short.
                                val last = live.last()
                                val dist = hypot(
                                    change.position.x - last.x * size.width,
                                    change.position.y - last.y * size.height
                                )
                                if (dist >= 2.dp.toPx()) {
                                    live.add(
                                        Pt(
                                            change.position.x / size.width,
                                            change.position.y / size.height
                                        )
                                    )
                                }
                                change.consume()
                            }
                        }
                        if (live.isNotEmpty()) {
                            emit.value(MarkStroke(colorNow.value, widthNow.value, live.toList()))
                        }
                        live.clear()
                    }
                }
            )
    ) {
        drawIntoCanvas { canvas ->
            paintStrokes(canvas.nativeCanvas, strokes, size.width, size.height)
            if (live.isNotEmpty()) {
                paintStrokes(
                    canvas.nativeCanvas,
                    listOf(MarkStroke(penColor, penWidth, live.toList())),
                    size.width, size.height
                )
            }
        }
    }
}

@Composable
private fun MarkupControls(
    penColor: Int,
    penWidth: Float,
    wheelOpen: Boolean,
    hue: Float,
    sat: Float,
    value: Float,
    canUndo: Boolean,
    onWidth: (Float) -> Unit,
    onPreset: (Int) -> Unit,
    onToggleWheel: () -> Unit,
    onCloseWheel: () -> Unit,
    onWheel: (Float, Float, Float) -> Unit,
    onUndo: () -> Unit,
    onClear: () -> Unit
) {
    Column(
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Thickness", style = MaterialTheme.typography.bodyMedium)
            Slider(
                value = penWidth,
                onValueChange = onWidth,
                valueRange = MIN_PEN..MAX_PEN,
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp)
            )
            // A dot at the pen's actual relative size, so the slider shows
            // what it does before anything is drawn.
            Canvas(Modifier.size(30.dp)) {
                drawCircle(
                    color = Color(penColor),
                    radius = (penWidth / MAX_PEN * (size.minDimension / 2f)).coerceAtLeast(1.5f)
                )
            }
        }

        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            PEN_PRESETS.forEach { c ->
                ColorDot(
                    fill = SolidColor(Color(c)),
                    selected = !wheelOpen && penColor == c,
                    onClick = { onPreset(c) }
                )
            }
            ColorDot(
                fill = Brush.sweepGradient(HUE_RING),
                // Ringed while the wheel is open, and also whenever the pen
                // holds a color no preset can represent. Otherwise closing
                // the wheel leaves a row where nothing is marked and the
                // active color has no home.
                selected = wheelOpen || penColor !in PEN_PRESETS,
                onClick = onToggleWheel
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            IconButton(onClick = onUndo, enabled = canUndo) {
                Icon(Icons.AutoMirrored.Filled.Undo, "Undo last stroke")
            }
            TextButton(onClick = onClear, enabled = canUndo) { Text("Clear") }
            Spacer(Modifier.weight(1f))
            Text(
                if (wheelOpen) "Drag around the wheel to pick" else "Draw on the photo",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
            )
        }

        if (wheelOpen) {
            ColorWheel(
                hue = hue, sat = sat, value = value,
                onChange = onWheel, onConfirm = onCloseWheel
            )
        }
    }
}

@Composable
private fun ColorDot(fill: Brush, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(fill)
            .border(
                width = if (selected) 3.dp else 1.dp,
                color = if (selected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.outline,
                shape = CircleShape
            )
            .clickable { onClick() }
    )
}

/**
 * Hue and saturation wheel with a lightness slider under it.
 *
 * The wheel is two blended gradients rather than a per-pixel bitmap: a sweep
 * for hue and a white radial fade for saturation, with a black veil for
 * lightness. It recomposes at gesture speed with no allocation, which a
 * pixel-built wheel would not.
 */
@Composable
private fun ColorWheel(
    hue: Float,
    sat: Float,
    value: Float,
    onChange: (Float, Float, Float) -> Unit,
    onConfirm: () -> Unit
) {
    val emit = rememberUpdatedState(onChange)
    val valueNow = rememberUpdatedState(value)

    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        // The wheel is round, so the corners of its row are dead space. The
        // confirm button goes there rather than on a line of its own, which
        // would cost the preview image another strip of height.
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally)
        ) {
            Canvas(
                Modifier
                    .size(168.dp)
                    .pointerInput(Unit) {
                        detectDragGestures(
                            onDragStart = { pos ->
                                val (h, s) = hueSatAt(pos, size.width.toFloat(), size.height.toFloat())
                                emit.value(h, s, valueNow.value)
                            },
                            onDrag = { change, _ ->
                                change.consume()
                                val (h, s) = hueSatAt(
                                    change.position, size.width.toFloat(), size.height.toFloat()
                                )
                                emit.value(h, s, valueNow.value)
                            }
                        )
                    }
                    .pointerInput(Unit) {
                        detectTapGestures { pos ->
                            val (h, s) = hueSatAt(pos, size.width.toFloat(), size.height.toFloat())
                            emit.value(h, s, valueNow.value)
                        }
                    }
            ) {
                val radius = size.minDimension / 2f
                val center = Offset(size.width / 2f, size.height / 2f)
                drawCircle(Brush.sweepGradient(HUE_RING, center), radius, center)
                // White fading outward gives saturation. The fade ends on
                // transparent white, not Color.Transparent: transparent black
                // would drag a grey cast through the middle of the wheel.
                drawCircle(
                    Brush.radialGradient(
                        listOf(Color.White, Color.White.copy(alpha = 0f)),
                        center, radius
                    ),
                    radius, center
                )
                if (value < 1f) {
                    drawCircle(Color.Black.copy(alpha = 1f - value), radius, center)
                }
                val rad = Math.toRadians(hue.toDouble())
                val marker = Offset(
                    center.x + (cos(rad).toFloat() * sat * radius),
                    center.y + (sin(rad).toFloat() * sat * radius)
                )
                drawCircle(Color.Black.copy(alpha = 0.55f), 10.dp.toPx(), marker, style = Stroke(3.dp.toPx()))
                drawCircle(Color.White, 10.dp.toPx(), marker, style = Stroke(1.5.dp.toPx()))
            }

            Button(onClick = onConfirm) { Text("OK") }
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Lightness", style = MaterialTheme.typography.bodySmall)
            Slider(
                value = value,
                onValueChange = { emit.value(hue, sat, it) },
                valueRange = 0f..1f,
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp)
            )
            Box(
                Modifier
                    .size(width = 44.dp, height = 24.dp)
                    .clip(CircleShape)
                    .background(Color(hsvColor(hue, sat, value)))
                    .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
            )
        }
    }
}

@Composable
private fun CropOverlay(rect: List<Float>, onChange: (List<Float>) -> Unit) {
    val rectState = rememberUpdatedState(rect)
    val onChangeState = rememberUpdatedState(onChange)
    var mode by remember { mutableStateOf(0) } // 0 none, 1 TL, 2 TR, 3 BL, 4 BR, 5 move

    Canvas(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { pos ->
                        val r = rectState.value
                        val w = size.width.toFloat()
                        val h = size.height.toFloat()
                        val lx = r[0] * w; val ty = r[1] * h
                        val rx = r[2] * w; val by = r[3] * h
                        val grab = 48.dp.toPx()
                        fun near(x: Float, y: Float) = abs(pos.x - x) < grab && abs(pos.y - y) < grab
                        mode = when {
                            near(lx, ty) -> 1
                            near(rx, ty) -> 2
                            near(lx, by) -> 3
                            near(rx, by) -> 4
                            pos.x in lx..rx && pos.y in ty..by -> 5
                            else -> 0
                        }
                    },
                    onDrag = { change, drag ->
                        change.consume()
                        if (mode == 0) return@detectDragGestures
                        val r = rectState.value
                        var l = r[0]; var t = r[1]; var rr = r[2]; var b = r[3]
                        val dx = drag.x / size.width.toFloat()
                        val dy = drag.y / size.height.toFloat()
                        val min = 0.08f
                        when (mode) {
                            1 -> { l = (l + dx).coerceIn(0f, rr - min); t = (t + dy).coerceIn(0f, b - min) }
                            2 -> { rr = (rr + dx).coerceIn(l + min, 1f); t = (t + dy).coerceIn(0f, b - min) }
                            3 -> { l = (l + dx).coerceIn(0f, rr - min); b = (b + dy).coerceIn(t + min, 1f) }
                            4 -> { rr = (rr + dx).coerceIn(l + min, 1f); b = (b + dy).coerceIn(t + min, 1f) }
                            5 -> {
                                val wN = rr - l; val hN = b - t
                                l = (l + dx).coerceIn(0f, 1f - wN)
                                t = (t + dy).coerceIn(0f, 1f - hN)
                                rr = l + wN; b = t + hN
                            }
                        }
                        onChangeState.value(listOf(l, t, rr, b))
                    },
                    onDragEnd = { mode = 0 }
                )
            }
    ) {
        val w = size.width
        val h = size.height
        val l = rect[0] * w; val t = rect[1] * h
        val r = rect[2] * w; val b = rect[3] * h
        val dim = Color.Black.copy(alpha = 0.55f)

        drawRect(dim, size = Size(w, t))
        drawRect(dim, topLeft = Offset(0f, b), size = Size(w, h - b))
        drawRect(dim, topLeft = Offset(0f, t), size = Size(l, b - t))
        drawRect(dim, topLeft = Offset(r, t), size = Size(w - r, b - t))

        drawRect(
            Color.White,
            topLeft = Offset(l, t),
            size = Size(r - l, b - t),
            style = Stroke(width = 2.dp.toPx())
        )

        val grid = Color.White.copy(alpha = 0.5f)
        val gw = 1.dp.toPx()
        drawLine(grid, Offset(l + (r - l) / 3f, t), Offset(l + (r - l) / 3f, b), gw)
        drawLine(grid, Offset(l + 2f * (r - l) / 3f, t), Offset(l + 2f * (r - l) / 3f, b), gw)
        drawLine(grid, Offset(l, t + (b - t) / 3f), Offset(r, t + (b - t) / 3f), gw)
        drawLine(grid, Offset(l, t + 2f * (b - t) / 3f), Offset(r, t + 2f * (b - t) / 3f), gw)

        val hs = 6.dp.toPx()
        listOf(Offset(l, t), Offset(r, t), Offset(l, b), Offset(r, b)).forEach {
            drawCircle(Color.White, hs, it)
        }
    }
}
