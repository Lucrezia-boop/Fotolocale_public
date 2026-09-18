package com.lucrezia.fotolocale

import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Rotate90DegreesCw
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private enum class VideoTab(val label: String) {
    ADJUST("Adjust"), FILTERS("Filters"), CROP("Crop"), SPEED("Speed")
}

/**
 * Speed stops for the slider, symmetric around 1x: every notch is a factor a
 * person would actually pick, and 1x sits dead centre.
 */
private val SPEED_STOPS = listOf(
    1f / 16, 1f / 12, 1f / 8, 1f / 6, 1f / 4, 1f / 3, 1f / 2, 2f / 3, 3f / 4,
    1f,
    1.25f, 1.5f, 2f, 3f, 4f, 6f, 8f, 12f, 16f
)
private val SPEED_ONE = SPEED_STOPS.indexOf(1f)

/** MP4 track durations overflow past about 13 hours; stay clear of it. */
private const val MAX_OUTPUT_MS = 12L * 3600L * 1000L

private fun trimNum(f: Float): String {
    val r = (f * 100).roundToInt() / 100f
    return if (abs(r - r.roundToInt()) < 0.001f) r.roundToInt().toString()
    else String.format(Locale.US, "%.2f", r).trimEnd('0').trimEnd('.')
}

/** "1/4x" for clean fractions, "0.67x" otherwise. */
private fun speedMain(f: Float): String {
    if (f >= 1f) return "${trimNum(f)}x"
    val inv = 1f / f
    return if (abs(inv - inv.roundToInt()) < 0.01f) "1/${inv.roundToInt()}x" else "${trimNum(f)}x"
}

private fun speedSub(f: Float): String = when {
    abs(f - 1f) < 0.001f -> "original speed"
    f > 1f -> "${trimNum(f)}x faster"
    else -> "${trimNum(1f / f)}x slower"
}

private val FULL_CROP = listOf(0f, 0f, 1f, 1f)

private fun fmtMs(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
    else String.format(Locale.US, "%d:%02d", s / 60, s % 60)
}

private fun rotateQuarters(src: Bitmap, quarters: Int): Bitmap {
    val q = ((quarters % 4) + 4) % 4
    if (q == 0) return src
    val m = Matrix()
    m.postRotate(90f * q)
    return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideoEditorScreen(
    vm: AppViewModel,
    actions: AppActions,
    mediaId: Long,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val item = remember(vm.media, vm.vaultMedia, vm.externalItem) { vm.findItem(mediaId) }
    if (item == null || !item.isVideo) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    // Opened from another app: readable through the sender's uri grant, which
    // is usually read-only, so an overwrite may have to become a copy.
    val isExternal = item.id == EXTERNAL_ITEM_ID

    var durationMs by remember { mutableLongStateOf(item.durationMs) }
    var startMs by remember { mutableLongStateOf(0L) }
    var endMs by remember { mutableLongStateOf(item.durationMs.coerceAtLeast(1L)) }
    var previewMs by remember { mutableLongStateOf(0L) }
    var params by remember { mutableStateOf(ColorParams()) }
    var rotQ by remember { mutableStateOf(0) }
    var crop by remember { mutableStateOf(FULL_CROP) }
    var tab by remember { mutableStateOf(VideoTab.ADJUST) }
    var speedIdx by remember { mutableIntStateOf(SPEED_ONE) }
    var keepAudio by remember { mutableStateOf(true) }
    val speed = SPEED_STOPS[speedIdx]
    val untrimmed = startMs <= 0L && endMs >= durationMs
    val outputMs = ((endMs - startMs) / speed.toDouble()).roundToLong()
    // Slow-down of the whole clip with the pixels untouched: frames are
    // copied as they are, so nothing is lost.
    val lossless = speed <= 1f && untrimmed && params == ColorParams() && crop == FULL_CROP

    var frame by remember { mutableStateOf<Bitmap?>(null) }
    var strip by remember { mutableStateOf<List<Bitmap>>(emptyList()) }

    var saveMenu by remember { mutableStateOf(false) }
    var rendering by remember { mutableStateOf(false) }
    var renderProgress by remember { mutableFloatStateOf(0f) }
    val cancelFlag = remember { AtomicBoolean(false) }

    // Duration fallback and the timeline thumbnails, once.
    LaunchedEffect(item.id) {
        val d = withContext(Dispatchers.IO) {
            if (item.durationMs > 0) item.durationMs
            else try {
                val mmr = MediaMetadataRetriever()
                if (item.uri.scheme == "content") mmr.setDataSource(context, item.uri)
                else mmr.setDataSource(item.uri.path)
                val v = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                mmr.release()
                v
            } catch (e: Exception) {
                0L
            }
        }.coerceAtLeast(1000L)
        durationMs = d
        endMs = d
        strip = withContext(Dispatchers.IO) {
            try {
                val mmr = MediaMetadataRetriever()
                if (item.uri.scheme == "content") mmr.setDataSource(context, item.uri)
                else mmr.setDataSource(item.uri.path)
                val out = ArrayList<Bitmap>()
                for (i in 0 until 8) {
                    val t = d * (i * 2 + 1) / 16
                    mmr.getScaledFrameAtTime(
                        t * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 192, 192
                    )?.let { out.add(it) }
                }
                mmr.release()
                out
            } catch (e: Exception) {
                emptyList()
            }
        }
    }

    // Preview frame follows scrubbing and rotation.
    LaunchedEffect(item.id, previewMs, rotQ) {
        val b = withContext(Dispatchers.IO) {
            VideoEdit.frameAt(context, item.uri, previewMs)?.let { rotateQuarters(it, rotQ) }
        }
        if (b != null) frame = b
    }

    fun spec(): VideoEditSpec = VideoEditSpec(
        startUs = startMs * 1000L,
        endUs = endMs * 1000L,
        cropL = crop[0], cropT = crop[1], cropR = crop[2], cropB = crop[3],
        rotateQuarters = rotQ,
        params = params,
        speed = speed,
        keepAudio = keepAudio,
        untrimmed = untrimmed
    )

    suspend fun render(): Pair<File, VideoEditResult>? {
        val temp = File(context.cacheDir, "vedit_${System.currentTimeMillis()}.mp4")
        cancelFlag.set(false)
        renderProgress = 0f
        rendering = true
        val result = withContext(Dispatchers.Default) {
            VideoEdit.transcode(context, item.uri, spec(), temp, cancelFlag) { p ->
                renderProgress = p
            }
        }
        rendering = false
        if (result == null) {
            temp.delete()
            if (!cancelFlag.get()) actions.toast("Render failed")
            return null
        }
        return Pair(temp, result)
    }

    /** Refuses renders MP4 cannot hold; true when it is safe to go ahead. */
    fun lengthOk(): Boolean {
        if (outputMs <= MAX_OUTPUT_MS) return true
        actions.toast("Result would run over 12 hours: pick a smaller slow-down or trim first")
        return false
    }

    fun saveCopy() {
        if (!lengthOk()) return
        scope.launch {
            val r = render() ?: return@launch
            val (temp, res) = r
            if (item.isPrivate) {
                vm.addVaultVideoCopy(item, temp, res.width, res.height, res.durationMs) { ok ->
                    temp.delete()
                    actions.toast(if (ok) "Copy saved in the hidden album" else "Save failed")
                    if (ok) onBack()
                }
            } else {
                val ok = withContext(Dispatchers.IO) {
                    VideoEdit.saveVideoCopyPublic(context, temp, item.name)
                }
                temp.delete()
                actions.toast(if (ok) "Saved copy to Pictures/Fotolocale" else "Save failed")
                if (ok) {
                    vm.rescan()
                    onBack()
                }
            }
        }
    }

    fun saveOverwrite() {
        if (!lengthOk()) return
        scope.launch {
            val r = render() ?: return@launch
            val (temp, res) = r
            if (item.isPrivate) {
                vm.overwriteVaultVideo(item, temp, res.width, res.height, res.durationMs) { ok ->
                    temp.delete()
                    actions.toast(if (ok) "Original overwritten" else "Overwrite failed")
                    if (ok) {
                        evictImageCaches(context, item.uri)
                        onBack()
                    }
                }
            } else {
                actions.requestWrite(listOf(item.uri)) { granted ->
                    if (!granted) {
                        temp.delete()
                        actions.toast("Overwrite cancelled")
                    } else {
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                VideoEdit.overwriteVideoPublic(context, item.uri, temp)
                            }
                            if (ok) {
                                temp.delete()
                                actions.toast("Original overwritten")
                                vm.rescan()
                                onBack()
                            } else if (isExternal) {
                                // Read-only handover: keep the render rather
                                // than throw away the whole transcode.
                                val copied = withContext(Dispatchers.IO) {
                                    VideoEdit.saveVideoCopyPublic(context, temp, item.name)
                                }
                                temp.delete()
                                actions.toast(
                                    if (copied) "File is read-only; copy saved to Pictures/Fotolocale"
                                    else "Overwrite failed"
                                )
                                if (copied) {
                                    vm.rescan()
                                    onBack()
                                }
                            } else {
                                temp.delete()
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
                title = { Text("Edit video") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Discard and go back")
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { saveMenu = true }) {
                            Icon(Icons.Default.Check, "Save")
                        }
                        DropdownMenu(expanded = saveMenu, onDismissRequest = { saveMenu = false }) {
                            DropdownMenuItem(
                                text = { Text("Save copy") },
                                onClick = { saveMenu = false; saveCopy() }
                            )
                            DropdownMenuItem(
                                text = { Text("Overwrite original") },
                                onClick = { saveMenu = false; saveOverwrite() }
                            )
                        }
                    }
                }
            )
        }) { pad ->
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(pad)
            ) {
                // ---- preview with optional crop overlay ----
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .background(Color.Black),
                    contentAlignment = Alignment.Center
                ) {
                    frame?.let { bmp ->
                        var boxSize by remember { mutableStateOf(IntSize.Zero) }
                        Box(
                            Modifier
                                .fillMaxSize()
                                .onSizeChanged { boxSize = it }
                        ) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = null,
                                contentScale = ContentScale.Fit,
                                colorFilter = ColorFilter.colorMatrix(composeColorMatrix(params)),
                                modifier = Modifier.fillMaxSize()
                            )
                            if (tab == VideoTab.CROP && boxSize.width > 0) {
                                VideoCropOverlay(
                                    bmpW = bmp.width,
                                    bmpH = bmp.height,
                                    container = boxSize,
                                    crop = crop,
                                    onCrop = { crop = it }
                                )
                            }
                        }
                    } ?: CircularProgressIndicator()
                }

                // ---- trim timeline with two big handles ----
                TrimTimeline(
                    strip = strip,
                    durationMs = durationMs,
                    startMs = startMs,
                    endMs = endMs,
                    onStart = { v ->
                        startMs = v.coerceIn(0L, endMs - 500L)
                        previewMs = startMs
                    },
                    onEnd = { v ->
                        endMs = v.coerceIn(startMs + 500L, durationMs)
                        previewMs = endMs
                    },
                    onScrub = { v -> previewMs = v.coerceIn(0L, durationMs) }
                )
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(fmtMs(startMs), style = MaterialTheme.typography.labelSmall)
                    Text(
                        "cut: ${fmtMs(endMs - startMs)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(fmtMs(endMs), style = MaterialTheme.typography.labelSmall)
                }

                // ---- tabs ----
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    VideoTab.entries.forEach { t ->
                        FilterChip(
                            selected = tab == t,
                            onClick = { tab = t },
                            label = { Text(t.label) }
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = { rotQ = (rotQ + 1) % 4 }) {
                        Icon(Icons.Default.Rotate90DegreesCw, "Rotate")
                    }
                }

                when (tab) {
                    VideoTab.ADJUST -> Column(Modifier.padding(horizontal = 16.dp)) {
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
                    VideoTab.FILTERS -> LazyRow(
                        Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(FilterType.entries) { f ->
                            FilterChip(
                                selected = params.filter == f,
                                onClick = { params = params.copy(filter = f) },
                                label = { Text(f.label) }
                            )
                        }
                    }
                    VideoTab.CROP -> Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Drag the corners on the preview. The crop applies to every frame.",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { crop = FULL_CROP }) { Text("Reset crop") }
                    }
                    VideoTab.SPEED -> Column(Modifier.padding(horizontal = 16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                speedMain(speed),
                                style = MaterialTheme.typography.titleMedium,
                                color = if (speedIdx != SPEED_ONE) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                speedSub(speed),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = { speedIdx = SPEED_ONE },
                                enabled = speedIdx != SPEED_ONE
                            ) { Text("Reset") }
                        }
                        Slider(
                            value = speedIdx.toFloat(),
                            onValueChange = {
                                speedIdx = it.roundToInt().coerceIn(0, SPEED_STOPS.lastIndex)
                            },
                            valueRange = 0f..SPEED_STOPS.lastIndex.toFloat(),
                            steps = SPEED_STOPS.size - 2
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("16x slower", style = MaterialTheme.typography.labelSmall)
                            Text("16x faster", style = MaterialTheme.typography.labelSmall)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(checked = keepAudio, onCheckedChange = { keepAudio = it })
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "Keep audio",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                "result ${fmtMs(outputMs)}",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (outputMs > MAX_OUTPUT_MS) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.primary
                            )
                        }
                        Text(
                            when {
                                speedIdx == SPEED_ONE -> "Saves a permanent copy at the chosen speed."
                                lossless -> "Every original frame is kept untouched: no quality loss."
                                speed < 1f -> "Re-encoded at source quality or better (trim, crop or color is set)."
                                else -> "Re-encoded at source quality or better, up to 60 fps."
                            },
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }

        if (rendering) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center
            ) {
                Card {
                    Column(
                        Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("Rendering video\u2026", style = MaterialTheme.typography.titleSmall)
                        LinearProgressIndicator(
                            progress = { renderProgress },
                            modifier = Modifier.width(220.dp)
                        )
                        Text(
                            "${(renderProgress * 100).toInt()}%",
                            style = MaterialTheme.typography.bodySmall
                        )
                        OutlinedButton(onClick = { cancelFlag.set(true) }) { Text("Cancel") }
                    }
                }
            }
        }
    }
}

/**
 * Thumbnail strip with two oversized trim handles. The whole handle column is
 * a 44dp touch target; dragging between the handles scrubs the preview.
 */
@Composable
private fun TrimTimeline(
    strip: List<Bitmap>,
    durationMs: Long,
    startMs: Long,
    endMs: Long,
    onStart: (Long) -> Unit,
    onEnd: (Long) -> Unit,
    onScrub: (Long) -> Unit
) {
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .height(64.dp)
            .clip(RoundedCornerShape(10.dp))
    ) {
        val density = LocalDensity.current
        val widthPx = with(density) { maxWidth.toPx() }
        val handleW = with(density) { 22.dp.toPx() }
        val touchW = with(density) { 44.dp.toPx() }
        // Gesture coroutines outlive recompositions; read live values through
        // rememberUpdatedState or the drags act on stale positions.
        val liveStart = androidx.compose.runtime.rememberUpdatedState(startMs)
        val liveEnd = androidx.compose.runtime.rememberUpdatedState(endMs)
        val liveOnStart = androidx.compose.runtime.rememberUpdatedState(onStart)
        val liveOnEnd = androidx.compose.runtime.rememberUpdatedState(onEnd)
        val liveOnScrub = androidx.compose.runtime.rememberUpdatedState(onScrub)
        fun msToPx(ms: Long): Float =
            if (durationMs <= 0) 0f else widthPx * ms / durationMs
        fun pxToMs(px: Float): Long =
            if (widthPx <= 0f) 0L else (durationMs * (px / widthPx)).roundToLong()

        // Thumbnails.
        Row(Modifier.fillMaxSize()) {
            if (strip.isEmpty()) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                )
            } else {
                strip.forEach { b ->
                    Image(
                        bitmap = b.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    )
                }
            }
        }
        // Dim outside the selection.
        val sx = msToPx(startMs)
        val ex = msToPx(endMs)
        Box(
            Modifier
                .offset { IntOffset(0, 0) }
                .width(with(density) { sx.toDp() })
                .fillMaxHeight()
                .background(Color.Black.copy(alpha = 0.6f))
        )
        Box(
            Modifier
                .offset { IntOffset(ex.toInt(), 0) }
                .width(with(density) { (widthPx - ex).coerceAtLeast(0f).toDp() })
                .fillMaxHeight()
                .background(Color.Black.copy(alpha = 0.6f))
        )
        // Selection border.
        Canvas(Modifier.fillMaxSize()) {
            drawRect(
                color = Color.White,
                topLeft = Offset(sx, 0f),
                size = Size(ex - sx, size.height),
                style = Stroke(width = 2.dp.toPx())
            )
        }
        // Scrub between handles.
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(durationMs) {
                    detectDragGestures(
                        onDragStart = { pos -> liveOnScrub.value(pxToMs(pos.x)) }
                    ) { change, _ ->
                        change.consume()
                        liveOnScrub.value(pxToMs(change.position.x))
                    }
                }
        )
        // Start handle.
        Box(
            Modifier
                .offset { IntOffset((sx - touchW / 2f).toInt(), 0) }
                .width(with(density) { touchW.toDp() })
                .fillMaxHeight()
                .pointerInput(durationMs) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        liveOnStart.value(pxToMs(msToPx(liveStart.value) + drag.x))
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Box(
                Modifier
                    .width(with(density) { handleW.toDp() })
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(7.dp))
                    .background(MaterialTheme.colorScheme.primary)
            )
        }
        // End handle.
        Box(
            Modifier
                .offset { IntOffset((ex - touchW / 2f).toInt(), 0) }
                .width(with(density) { touchW.toDp() })
                .fillMaxHeight()
                .pointerInput(durationMs) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        liveOnEnd.value(pxToMs(msToPx(liveEnd.value) + drag.x))
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Box(
                Modifier
                    .width(with(density) { handleW.toDp() })
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(7.dp))
                    .background(MaterialTheme.colorScheme.primary)
            )
        }
    }
}

/** Corner-draggable crop rectangle drawn over the fitted preview frame. */
@Composable
private fun VideoCropOverlay(
    bmpW: Int,
    bmpH: Int,
    container: IntSize,
    crop: List<Float>,
    onCrop: (List<Float>) -> Unit
) {
    // Fitted image rect inside the container (ContentScale.Fit, centered).
    val cw = container.width.toFloat()
    val ch = container.height.toFloat()
    val scale = minOf(cw / bmpW, ch / bmpH)
    val iw = bmpW * scale
    val ih = bmpH * scale
    val ix = (cw - iw) / 2f
    val iy = (ch - ih) / 2f
    val img = Rect(ix, iy, ix + iw, iy + ih)

    val liveCrop = androidx.compose.runtime.rememberUpdatedState(crop)
    val liveOnCrop = androidx.compose.runtime.rememberUpdatedState(onCrop)

    fun rectPx(): Rect = Rect(
        img.left + liveCrop.value[0] * img.width,
        img.top + liveCrop.value[1] * img.height,
        img.left + liveCrop.value[2] * img.width,
        img.top + liveCrop.value[3] * img.height
    )

    Canvas(
        Modifier
            .fillMaxSize()
            .pointerInput(bmpW, bmpH, container) {
                var corner = -1
                var moveAll = false
                detectDragGestures(
                    onDragStart = { pos ->
                        val r = rectPx()
                        val corners = listOf(
                            Offset(r.left, r.top), Offset(r.right, r.top),
                            Offset(r.left, r.bottom), Offset(r.right, r.bottom)
                        )
                        corner = corners.indexOfFirst { (it - pos).getDistance() < 56f }
                        moveAll = corner < 0 && r.contains(pos)
                    },
                    onDragEnd = { corner = -1; moveAll = false }
                ) { change, drag ->
                    change.consume()
                    val dx = drag.x / img.width
                    val dy = drag.y / img.height
                    val cc = liveCrop.value
                    var (l, t, r2, b) = listOf(cc[0], cc[1], cc[2], cc[3])
                    when (corner) {
                        0 -> { l += dx; t += dy }
                        1 -> { r2 += dx; t += dy }
                        2 -> { l += dx; b += dy }
                        3 -> { r2 += dx; b += dy }
                        else -> if (moveAll) {
                            val w = r2 - l
                            val h = b - t
                            l = (l + dx).coerceIn(0f, 1f - w)
                            t = (t + dy).coerceIn(0f, 1f - h)
                            r2 = l + w
                            b = t + h
                        }
                    }
                    l = l.coerceIn(0f, 1f)
                    t = t.coerceIn(0f, 1f)
                    r2 = r2.coerceIn(0f, 1f)
                    b = b.coerceIn(0f, 1f)
                    if (r2 - l >= 0.1f && b - t >= 0.1f) liveOnCrop.value(listOf(l, t, r2, b))
                }
            }
    ) {
        val r = rectPx()
        val dim = Color.Black.copy(alpha = 0.55f)
        drawRect(dim, Offset(img.left, img.top), Size(img.width, r.top - img.top))
        drawRect(dim, Offset(img.left, r.bottom), Size(img.width, img.bottom - r.bottom))
        drawRect(dim, Offset(img.left, r.top), Size(r.left - img.left, r.height))
        drawRect(dim, Offset(r.right, r.top), Size(img.right - r.right, r.height))
        drawRect(
            color = Color.White,
            topLeft = Offset(r.left, r.top),
            size = Size(r.width, r.height),
            style = Stroke(width = 2.dp.toPx())
        )
        listOf(
            Offset(r.left, r.top), Offset(r.right, r.top),
            Offset(r.left, r.bottom), Offset(r.right, r.bottom)
        ).forEach { c ->
            drawCircle(Color.White, radius = 10.dp.toPx() / 2f, center = c)
        }
    }
}
