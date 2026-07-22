@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.lucrezia.fotolocale

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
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
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs

enum class EditorTab(val label: String) { ADJUST("Adjust"), FILTERS("Filters"), CROP("Crop") }

private val DEFAULT_CROP = listOf(0.05f, 0.05f, 0.95f, 0.95f)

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
    val item = remember(vm.media, vm.vaultMedia) {
        (vm.media + vm.vaultMedia).firstOrNull { it.id == mediaId }
    }
    if (item == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }

    var original by remember { mutableStateOf<Bitmap?>(null) }
    var base by remember { mutableStateOf<Bitmap?>(null) }
    val ops = remember { mutableStateListOf<EditOp>() }
    var params by remember { mutableStateOf(ColorParams()) }
    var tab by remember { mutableStateOf(EditorTab.ADJUST) }
    var crop by remember { mutableStateOf(DEFAULT_CROP) }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(item.id) {
        val b = loadBitmap(context, item.uri, 2048)
        original = b
        base = b
    }

    fun rotate() {
        base?.let {
            base = rotate90(it)
            ops.add(EditOp.Rotate90)
        }
    }

    fun applyCrop() {
        base?.let {
            base = cropNormalized(it, crop)
            ops.add(EditOp.Crop(crop[0], crop[1], crop[2], crop[3]))
            crop = DEFAULT_CROP
            tab = EditorTab.ADJUST
        }
    }

    fun resetAll() {
        base = original
        ops.clear()
        params = ColorParams()
        crop = DEFAULT_CROP
    }

    suspend fun renderFull(): Bitmap? = withContext(Dispatchers.Default) {
        val full = loadBitmapFull(context, item.uri) ?: return@withContext null
        applyColor(applyOps(full, ops.toList()), params)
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
                            saving = false
                            actions.toast(if (ok) "Original overwritten" else "Overwrite failed")
                            if (ok) {
                                vm.rescan()
                                onBack()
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
