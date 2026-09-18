@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.lucrezia.fotolocale

import android.content.res.AssetFileDescriptor
import android.provider.MediaStore
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledIconToggleButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.util.Locale

@Composable
fun ViewerScreen(
    vm: AppViewModel,
    actions: AppActions,
    albumId: String,
    mediaId: Long,
    onBack: () -> Unit,
    onEdit: (Long) -> Unit
) {
    val isExternal = albumId == EXTERNAL_ID
    val albums = remember(vm.media, vm.vaultMedia, vm.prefs) {
        deriveAlbums(vm.media, vm.vault.albums, vm.vaultMedia, vm.prefs)
    }
    val album = albums.firstOrNull { it.id == albumId }
    val rules = vm.sortRulesFor(albumId)
    val typeFilter = vm.filterFor(albumId)
    val items = if (isExternal) {
        remember(vm.externalItem) { listOfNotNull(vm.externalItem) }
    } else {
        remember(album?.items, rules, typeFilter) {
            (album?.items ?: emptyList())
                .filter { matchesTypeFilter(it, typeFilter) }
                .sortedWith(comparatorFor(rules))
        }
    }
    if (items.isEmpty()) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val startIndex = items.indexOfFirst { it.id == mediaId }.coerceAtLeast(0)
    val pager = rememberPagerState(
        initialPage = startIndex.coerceAtMost(items.size - 1)
    ) { items.size }
    var chrome by remember { mutableStateOf(true) }
    var confirmPrivateDelete by remember { mutableStateOf(false) }
    var confirmForeignDelete by remember { mutableStateOf(false) }
    var showInfo by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isLandscape =
        LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    // The status bar follows the chrome: hiding both bars also hides the
    // system bar, and with it gone the window expands to the full panel, so
    // the content is genuinely fullscreen. Bars come back with the chrome
    // and are always restored when leaving the viewer.
    val view = LocalView.current
    DisposableEffect(chrome) {
        view.context.findActivity()?.window?.let { win ->
            val ctl = WindowCompat.getInsetsController(win, view)
            if (chrome) {
                ctl.show(WindowInsetsCompat.Type.systemBars())
            } else {
                ctl.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                ctl.hide(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose { }
    }
    // The item currently shown, tracked live so the teardown below can record
    // where the viewer was left. rememberUpdatedState keeps onDispose reading
    // the final page rather than the one captured when the effect first ran.
    val currentIdOnExit = rememberUpdatedState(
        items.getOrNull(pager.currentPage.coerceIn(0, items.size - 1))?.id
    )
    DisposableEffect(Unit) {
        onDispose {
            // Ask the grid underneath to reveal whatever was last on screen, so
            // paging through photos and pressing back returns to the right one.
            currentIdOnExit.value?.let { vm.requestGridReveal(it) }
            view.context.findActivity()?.window?.let { win ->
                WindowCompat.getInsetsController(win, view)
                    .show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    // One set of action icons, rendered in the top bar in portrait and in
    // the player's bottom bar (videos) in landscape. An item opened from
    // another app gets the same set: the sender's uri grant is what makes it
    // readable, and it is equally good for editing it.
    val deleteCurrent: () -> Unit = {
        val current = items[pager.currentPage.coerceIn(0, items.size - 1)]
        when {
            current.isPrivate -> confirmPrivateDelete = true
            // Only MediaStore uris can go through the system delete dialog.
            // Anything else came from a foreign provider and needs its own
            // confirmation, because there will be no system one and no trash.
            current.uri.authority != MediaStore.AUTHORITY -> confirmForeignDelete = true
            else -> actions.requestDelete(listOf(current.uri)) { ok ->
                if (ok) {
                    vm.rescan()
                    onBack()
                }
            }
        }
    }
    val actionIcons: @Composable () -> Unit = {
        val current = items[pager.currentPage.coerceIn(0, items.size - 1)]
        IconButton(onClick = { showInfo = true }) {
            Icon(Icons.Outlined.Info, "Media info", tint = Color.White)
        }
        IconButton(onClick = { onEdit(current.id) }) {
            Icon(Icons.Default.Edit, "Edit", tint = Color.White)
        }
        IconButton(onClick = deleteCurrent) {
            Icon(Icons.Default.Delete, "Delete", tint = Color.White)
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(state = pager, modifier = Modifier.fillMaxSize()) { pageIdx ->
            val m = items[pageIdx]
            if (m.isVideo) {
                VideoPage(
                    m = m,
                    isCurrent = pager.currentPage == pageIdx,
                    controlsVisible = chrome,
                    onToggleChrome = { chrome = !chrome },
                    extraActions = if (isLandscape) actionIcons else null
                )
            } else {
                ImagePage(m) { chrome = !chrome }
            }
        }
        if (chrome) {
            val current = items[pager.currentPage.coerceIn(0, items.size - 1)]
            if (isLandscape) {
                // Landscape: a slim strip hugging the system bar, title 20%
                // smaller, action icons handed to the player's bottom bar
                // for videos (kept here for images, which have none).
                Row(
                    Modifier
                        .align(Alignment.TopStart)
                        .fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.5f))
                        .statusBarsPadding(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White)
                    }
                    val base = androidx.compose.material3.MaterialTheme.typography.titleLarge
                    Text(
                        current.name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = Color.White,
                        style = base.copy(fontSize = base.fontSize * 0.8f),
                        modifier = Modifier.weight(1f)
                    )
                    if (!current.isVideo) actionIcons()
                }
            } else {
                TopAppBar(
                    title = { Text(current.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                        }
                    },
                    actions = { actionIcons() },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Black.copy(alpha = 0.5f),
                        titleContentColor = Color.White,
                        navigationIconContentColor = Color.White,
                        actionIconContentColor = Color.White
                    )
                )
            }
        }
    }

    if (showInfo) {
        MediaInfoDialog(
            item = items[pager.currentPage.coerceIn(0, items.size - 1)],
            onDismiss = { showInfo = false }
        )
    }

    if (confirmForeignDelete) {
        val current = items[pager.currentPage.coerceIn(0, items.size - 1)]
        AlertDialog(
            onDismissRequest = { confirmForeignDelete = false },
            title = { Text("Delete this file?") },
            text = {
                Text(
                    "\"${current.name}\" was handed over by another app, so Android " +
                        "shows no confirmation of its own and the file does not go to " +
                        "any trash. If the other app shared it read-only, the delete " +
                        "will simply be refused."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmForeignDelete = false
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            deleteForeignUri(context, current.uri)
                        }
                        if (ok) {
                            vm.rescan()
                            onBack()
                        } else {
                            actions.toast("The sending app does not allow deleting this file")
                        }
                    }
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { confirmForeignDelete = false }) { Text("Cancel") }
            }
        )
    }

    if (confirmPrivateDelete) {
        val current = items[pager.currentPage.coerceIn(0, items.size - 1)]
        AlertDialog(
            onDismissRequest = { confirmPrivateDelete = false },
            title = { Text("Delete hidden item?") },
            text = { Text("Hidden items are deleted permanently and cannot be recovered from any trash.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmPrivateDelete = false
                    vm.deleteVaultItems(listOf(current.id)) { onBack() }
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { confirmPrivateDelete = false }) { Text("Cancel") }
            }
        )
    }
}

private const val MIN_ZOOM = 1f
private const val MAX_ZOOM = 8f

@Composable
private fun ImagePage(m: MediaItem, onTap: () -> Unit) {
    var scale by remember(m.id) { mutableFloatStateOf(1f) }
    var offset by remember(m.id) { mutableStateOf(Offset.Zero) }

    // Keeps the image edge pinned to the screen edge while panning.
    fun clampOffset(o: Offset, s: Float, w: Float, h: Float): Offset {
        val maxX = w * (s - 1f) / 2f
        val maxY = h * (s - 1f) / 2f
        return Offset(o.x.coerceIn(-maxX, maxX), o.y.coerceIn(-maxY, maxY))
    }

    AsyncImage(
        model = m.uri,
        contentDescription = m.name,
        contentScale = ContentScale.Fit,
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(m.id) {
                detectTapGestures(
                    onDoubleTap = { pos ->
                        if (scale > 1f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            // Zoom in around the tapped point.
                            val target = 2.5f
                            val c = Offset(pos.x - size.width / 2f, pos.y - size.height / 2f)
                            scale = target
                            offset = clampOffset(
                                -c * (target - 1f), target,
                                size.width.toFloat(), size.height.toFloat()
                            )
                        }
                    },
                    onTap = { onTap() }
                )
            }
            .pointerInput(m.id) {
                // Free pinch zoom around the finger centroid, with one-finger
                // panning while zoomed. Events are consumed only while acting,
                // so at 1x a single-finger swipe still turns the pager page.
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val pinching = event.changes.count { it.pressed } > 1
                        if (pinching || scale > 1f) {
                            val zoom = event.calculateZoom()
                            val pan = event.calculatePan()
                            if (zoom != 1f || pan != Offset.Zero) {
                                val centroid = event.calculateCentroid(useCurrent = true)
                                val newScale = (scale * zoom).coerceIn(MIN_ZOOM, MAX_ZOOM)
                                val c = if (centroid.isSpecified) {
                                    centroid - Offset(size.width / 2f, size.height / 2f)
                                } else {
                                    Offset.Zero
                                }
                                // The point under the fingers stays under the
                                // fingers while the scale changes.
                                val o = c - (c - offset) * (newScale / scale) + pan
                                scale = newScale
                                offset = if (newScale > 1f) {
                                    clampOffset(
                                        o, newScale,
                                        size.width.toFloat(), size.height.toFloat()
                                    )
                                } else {
                                    Offset.Zero
                                }
                                event.changes.forEach {
                                    if (it.positionChanged()) it.consume()
                                }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                    if (scale <= 1.02f) {
                        scale = 1f
                        offset = Offset.Zero
                    }
                }
            }
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
            }
    )
}

private val SPEEDS = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
private val SKIPS = listOf(5, 10, 30)
private val WIDEST_SPEED = SPEEDS.map { "${it}x" }.maxByOrNull { it.length }!!
private val WIDEST_SKIP = SKIPS.map { "\u00B1$it s" }.maxByOrNull { it.length }!!

/**
 * Chip label pinned to the width of its widest possible value, so cycling
 * speeds or skip amounts never nudges the neighboring controls sideways.
 */
@Composable
private fun FixedLabel(text: String, widest: String) {
    Box(contentAlignment = Alignment.Center) {
        Text(widest, modifier = Modifier.alpha(0f))
        Text(text)
    }
}

private fun fmtTime(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
    else String.format(Locale.US, "%d:%02d", m, sec)
}

/**
 * libVLC-backed player: broad codec support, volume gain to 200%, double-tap
 * either half of the screen to skip back/forward, playback speed control,
 * loop mode.
 */
@Composable
private fun VideoPage(
    m: MediaItem,
    isCurrent: Boolean,
    controlsVisible: Boolean,
    onToggleChrome: () -> Unit,
    extraActions: (@Composable () -> Unit)? = null
) {
    val context = LocalContext.current
    var started by remember(m.id) { mutableStateOf(false) }

    // Poster until the user presses play; the heavy player exists only then.
    if (!started) {
        Box(Modifier.fillMaxSize()) {
            AsyncImage(
                model = m.uri,
                contentDescription = m.name,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(m.id) { detectTapGestures(onTap = { onToggleChrome() }) }
            )
            IconButton(
                onClick = { started = true },
                modifier = Modifier.align(Alignment.Center)
            ) {
                Icon(
                    Icons.Default.PlayCircle, "Play",
                    Modifier.size(72.dp),
                    tint = Color.White
                )
            }
        }
        return
    }

    val libVlc = remember(m.id) { LibVLC(context, arrayListOf("--audio-time-stretch")) }
    val player = remember(m.id) { MediaPlayer(libVlc) }
    var playing by remember(m.id) { mutableStateOf(true) }
    var lengthMs by remember(m.id) { mutableLongStateOf(0L) }
    var positionMs by remember(m.id) { mutableLongStateOf(0L) }
    var seeking by remember(m.id) { mutableStateOf(false) }
    var seekTarget by remember(m.id) { mutableFloatStateOf(0f) }
    var speedIdx by remember(m.id) { mutableIntStateOf(2) } // 1.0x
    var skipIdx by remember(m.id) { mutableIntStateOf(1) }  // 10 s
    var volume by remember(m.id) { mutableIntStateOf(100) } // 0..200 %
    var ended by remember(m.id) { mutableStateOf(false) }
    var skipFlash by remember(m.id) { mutableStateOf(0) } // -1 back, 1 forward
    var loop by remember { mutableStateOf(PlayerPrefs.loop(context)) }

    // Display aspect of the video (rotation and pixel shape applied), 0 until
    // libVLC has parsed the track. The surface is sized to it, see below.
    var videoAspect by remember(m.id) { mutableFloatStateOf(0f) }
    var frameDurMs by remember(m.id) { mutableLongStateOf(0L) }
    var surfaceSize by remember(m.id) { mutableStateOf(IntSize.Zero) }

    // Re-arming: libVLC keeps a finished input around as a dead thread, and
    // every later play or seek is sent to that dead thread and ignored. That
    // was the frozen end state. The fix is to load the media afresh the
    // moment it ends, then either park it paused on its last frame (normal)
    // or let it run from the start (loop). While a reload is in flight the
    // user's intent is recorded here and applied once the input is live.
    var rearming by remember(m.id) { mutableStateOf(false) }
    var rearmPause by remember(m.id) { mutableStateOf(false) }
    var rearmSeekMs by remember(m.id) { mutableLongStateOf(-1L) }

    // The descriptor behind the current Media, replaced on every reload.
    val afdHolder = remember(m.id) { arrayOfNulls<AssetFileDescriptor>(1) }

    // Resume like VLC: the saved position is read once, applied as soon as the
    // player reports a length (VLC cannot seek before the media is parsed),
    // and thereafter kept current so leaving mid-video returns here next time.
    val resumeTarget = remember(m.id) { ResumeStore.positionFor(context, m) }
    var resumeApplied by remember(m.id) { mutableStateOf(resumeTarget <= 0L) }

    /**
     * Hands libVLC a fresh Media. VLC's native engine cannot open Android
     * content:// uris directly (no access to the content resolver), which
     * leaves playback stuck at 0:00, so it gets an open file descriptor
     * instead, kept alive for the whole playback (VLC does not dup it). A new
     * descriptor per load also means a reload never inherits a read position
     * parked at the end of the file.
     */
    fun loadMedia() {
        val old = afdHolder[0]
        var afd: AssetFileDescriptor? = null
        val media = if (m.uri.scheme == "content") {
            afd = try {
                context.contentResolver.openAssetFileDescriptor(m.uri, "r")
            } catch (e: Exception) {
                null
            }
            val fd = afd
            if (fd != null) Media(libVlc, fd) else Media(libVlc, m.uri)
        } else {
            Media(libVlc, m.uri) // vault items are plain files; file:// works natively
        }
        media.setHWDecoderEnabled(true, false)
        player.media = media
        media.release()
        afdHolder[0] = afd
        // Setting the new media has already torn down the old input.
        try {
            old?.close()
        } catch (e: Exception) {
        }
    }

    /** Reads the display aspect and frame duration once libVLC knows them. */
    fun probeTrack() {
        val t = try {
            player.currentVideoTrack
        } catch (e: Exception) {
            null
        } ?: return
        if (frameDurMs <= 0L && t.frameRateNum > 0 && t.frameRateDen > 0) {
            frameDurMs = (1000L * t.frameRateDen / t.frameRateNum).coerceAtLeast(1L)
        }
        if (videoAspect <= 0f && t.width > 0 && t.height > 0) {
            // Orientations 4..7 transpose the picture, swapping its sides. The
            // sample aspect stretches the stored width, whichever way it ends
            // up facing on screen.
            val sar = if (t.sarNum > 0 && t.sarDen > 0) t.sarNum.toFloat() / t.sarDen else 1f
            val transposed = t.orientation in 4..7
            videoAspect = if (transposed) t.height / (t.width * sar) else (t.width * sar) / t.height
        }
    }

    fun frameMs(): Long {
        if (frameDurMs <= 0L) probeTrack()
        return if (frameDurMs > 0L) frameDurMs else 33L
    }

    fun rearm(pauseAtMs: Long) {
        rearming = true
        rearmPause = pauseAtMs >= 0L
        rearmSeekMs = pauseAtMs
        // Parking on the last frame starts playback for a moment; keep it silent.
        if (rearmPause) player.volume = 0
        loadMedia()
        player.play()
    }

    fun finishRearm() {
        if (!rearming) return
        rearming = false
        if (rearmPause) player.pause()
        val seekTo = rearmSeekMs
        if (seekTo >= 0L) {
            player.time = seekTo
            positionMs = seekTo
        }
        rearmPause = false
        rearmSeekMs = -1L
        player.volume = volume
    }

    DisposableEffect(m.id) {
        loadMedia()
        player.setEventListener { ev ->
            when (ev.type) {
                MediaPlayer.Event.EndReached -> {
                    // Watched to the end: drop the bookmark so it starts fresh.
                    ResumeStore.clear(context, m)
                    if (loop) {
                        rearm(-1L)
                    } else {
                        playing = false
                        ended = true
                        val len = if (lengthMs > 0) lengthMs else player.length
                        positionMs = len.coerceAtLeast(0L)
                        rearm((len - 2 * frameMs()).coerceAtLeast(0L))
                    }
                }
                // The fresh input is live and seekable: apply what was asked.
                MediaPlayer.Event.Playing -> finishRearm()
                MediaPlayer.Event.Vout -> probeTrack()
                MediaPlayer.Event.LengthChanged -> {
                    lengthMs = player.length
                    // First length report means the media is parsed and can be
                    // sought. Jump to the saved spot exactly once.
                    if (!resumeApplied && resumeTarget in 1 until player.length) {
                        player.time = resumeTarget
                        positionMs = resumeTarget
                    }
                    resumeApplied = true
                }
            }
        }
        player.play()
        onDispose {
            // Persist the last live position before the player goes away. Read
            // time before stop(), which resets it to 0.
            val pos = player.time
            val len = if (player.length > 0) player.length else lengthMs
            if (!ended && !rearming && pos > 0) {
                ResumeStore.save(context, m, pos, len)
            }
            player.setEventListener(null)
            player.stop()
            player.detachViews()
            player.release()
            libVlc.release()
            try {
                afdHolder[0]?.close()
            } catch (e: Exception) {
            }
        }
    }

    // A reload that never reaches Playing (unreadable file) must not leave
    // the controls waiting forever.
    LaunchedEffect(rearming) {
        if (rearming) {
            delay(4000)
            if (rearming) {
                rearming = false
                rearmPause = false
                rearmSeekMs = -1L
                player.volume = volume
            }
        }
    }

    fun pauseNow() {
        if (rearming) {
            rearmPause = true
        } else {
            player.pause()
        }
        playing = false
    }

    // If the pager scrolls this page out of the center, pause.
    LaunchedEffect(isCurrent) {
        if (!isCurrent && playing) pauseNow()
    }

    // Position poller for the seek bar. Also snapshots the resume point every
    // few seconds so a resume survives the app being killed outright, where
    // onDispose never runs. The store itself skips no-op and near-start writes.
    LaunchedEffect(m.id) {
        var sinceSaveMs = 0L
        while (true) {
            if (!seeking && !rearming) {
                positionMs = player.time
                if (lengthMs <= 0L) lengthMs = player.length
            }
            if (videoAspect <= 0f || frameDurMs <= 0L) probeTrack()
            if (resumeApplied && !ended && playing && !rearming) {
                sinceSaveMs += 250
                if (sinceSaveMs >= 3000) {
                    sinceSaveMs = 0
                    ResumeStore.save(context, m, player.time, player.length)
                }
            }
            delay(250)
        }
    }

    // A paused picture is not redrawn by libVLC when its surface changes size
    // (rotation). The surface keeps the video's aspect, so the old picture
    // scales without distortion, and once the new size has reached libVLC a
    // seek to the same instant repaints it sharp at the new resolution.
    LaunchedEffect(surfaceSize) {
        if (surfaceSize == IntSize.Zero) return@LaunchedEffect
        delay(150)
        if (!playing && !rearming && lengthMs > 0) {
            val t = player.time
            if (t >= 0) player.time = t
        }
    }

    // Brief on-screen arrow after a double-tap skip.
    LaunchedEffect(skipFlash) {
        if (skipFlash != 0) {
            delay(600)
            skipFlash = 0
        }
    }

    /** Seeks anywhere, including out of the end state; queued during a reload. */
    fun seekTo(ms: Long) {
        val len = if (lengthMs > 0) lengthMs else Long.MAX_VALUE
        val t = ms.coerceIn(0L, len)
        if (rearming) {
            rearmSeekMs = t
        } else {
            player.time = t
        }
        positionMs = t
        ended = false
    }

    fun skipBy(deltaSec: Int) {
        val from = if (rearming) positionMs else player.time.coerceAtLeast(0L)
        seekTo(from + deltaSec * 1000L)
    }

    /** Moves exactly one frame; pauses first, as frame stepping implies. */
    fun stepFrame(dir: Int) {
        if (rearming) return
        if (playing) pauseNow()
        seekTo(player.time + dir * frameMs())
    }

    fun togglePlay() {
        if (rearming) {
            // Flip what the reload will do once live. From the end state,
            // play means from the top, which is where a fresh load starts.
            rearmPause = !rearmPause
            playing = !rearmPause
            if (playing) {
                if (ended) rearmSeekMs = -1L
                ended = false
                player.volume = volume
            }
            return
        }
        if (ended) {
            player.time = 0L
            positionMs = 0L
            player.play()
            playing = true
            ended = false
        } else if (playing) {
            pauseNow()
        } else {
            player.play()
            playing = true
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // TextureView (attachViews' last argument) survives resizes, which a
        // SurfaceView did not: with a kept-alive activity (configChanges) its
        // geometry lagged rotation and a mid-rotation surface destroy could
        // unbind VLC's output entirely. The view itself is sized to the
        // video's aspect and centred, so black bars come from this box, and a
        // paused picture that libVLC does not redraw still scales uniformly
        // on rotation instead of being stretched to the new screen shape.
        val surfaceShape = if (videoAspect > 0f) Modifier.aspectRatio(videoAspect)
        else Modifier.fillMaxSize()
        AndroidView(
            factory = { ctx ->
                VLCVideoLayout(ctx).also { layout ->
                    player.attachViews(layout, null, false, true)
                }
            },
            modifier = Modifier
                .align(Alignment.Center)
                .then(surfaceShape)
                .onSizeChanged { surfaceSize = it }
        )

        // Gesture layer: tap toggles controls+chrome, double-tap halves skip.
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(m.id) {
                    detectTapGestures(
                        onTap = { onToggleChrome() },
                        onDoubleTap = { pos ->
                            val skip = SKIPS[skipIdx]
                            if (pos.x < size.width / 2f) {
                                skipBy(-skip)
                                skipFlash = -1
                            } else {
                                skipBy(skip)
                                skipFlash = 1
                            }
                        }
                    )
                }
        )

        if (skipFlash != 0) {
            Text(
                if (skipFlash < 0) "\u25C0\u25C0 ${SKIPS[skipIdx]} s" else "${SKIPS[skipIdx]} s \u25B6\u25B6",
                color = Color.White,
                style = androidx.compose.material3.MaterialTheme.typography.titleLarge,
                modifier = Modifier
                    .align(if (skipFlash < 0) Alignment.CenterStart else Alignment.CenterEnd)
                    .padding(horizontal = 32.dp)
                    .background(Color.Black.copy(alpha = 0.5f))
                    .padding(8.dp)
            )
        }

        if (controlsVisible) {
            IconButton(
                onClick = { togglePlay() },
                modifier = Modifier.align(Alignment.Center)
            ) {
                Icon(
                    if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                    if (playing) "Pause" else "Play",
                    Modifier.size(64.dp),
                    tint = Color.White
                )
            }

            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                // Seek bar with times.
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            "\u25C0",
                            color = Color.White,
                            style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
                            modifier = Modifier
                                .clickable { stepFrame(-1) }
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                        Text(
                            fmtTime(if (seeking) (seekTarget * lengthMs).toLong() else positionMs),
                            color = Color.White,
                            style = androidx.compose.material3.MaterialTheme.typography.labelSmall
                        )
                    }
                    Slider(
                        value = if (seeking) seekTarget
                        else if (lengthMs > 0) (positionMs.toFloat() / lengthMs).coerceIn(0f, 1f) else 0f,
                        onValueChange = {
                            seeking = true
                            seekTarget = it
                        },
                        onValueChangeFinished = {
                            if (lengthMs > 0) seekTo((seekTarget * lengthMs).toLong())
                            seeking = false
                        },
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                    )
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            "\u25B6",
                            color = Color.White,
                            style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
                            modifier = Modifier
                                .clickable { stepFrame(1) }
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                        Text(
                            fmtTime(lengthMs),
                            color = Color.White,
                            style = androidx.compose.material3.MaterialTheme.typography.labelSmall
                        )
                    }
                }
                // Speed, skip amount, loop, volume gain.
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = SPEEDS[speedIdx] != 1.0f,
                        onClick = {
                            speedIdx = (speedIdx + 1) % SPEEDS.size
                            player.rate = SPEEDS[speedIdx]
                        },
                        label = { FixedLabel("${SPEEDS[speedIdx]}x", WIDEST_SPEED) }
                    )
                    FilterChip(
                        selected = false,
                        onClick = { skipIdx = (skipIdx + 1) % SKIPS.size },
                        label = { FixedLabel("\u00B1${SKIPS[skipIdx]} s", WIDEST_SKIP) }
                    )
                    // Loop: filled accent when on, so its state reads at a glance.
                    FilledIconToggleButton(
                        checked = loop,
                        onCheckedChange = {
                            loop = it
                            PlayerPrefs.setLoop(context, it)
                        },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            Icons.Default.Repeat,
                            if (loop) "Loop on" else "Loop off",
                            Modifier.size(20.dp)
                        )
                    }
                    Icon(
                        Icons.AutoMirrored.Filled.VolumeUp, "Volume",
                        Modifier.size(18.dp),
                        tint = if (volume > 100) Color(0xFFFFB74D) else Color.White
                    )
                    Slider(
                        value = volume.toFloat(),
                        onValueChange = {
                            volume = it.toInt()
                            if (!rearming) player.volume = volume
                        },
                        valueRange = 0f..200f,
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .widthIn(max = 180.dp)
                    )
                    // Fixed width so the flexible slider never twitches as the
                    // figure changes length.
                    Box(contentAlignment = Alignment.CenterEnd) {
                        Text(
                            "200%",
                            color = Color.White,
                            style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
                            modifier = Modifier.alpha(0f)
                        )
                        Text(
                            "$volume%",
                            color = Color.White,
                            style = androidx.compose.material3.MaterialTheme.typography.labelSmall
                        )
                    }
                    extraActions?.let {
                        Spacer(Modifier.weight(1f))
                        it()
                    }
                }
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
