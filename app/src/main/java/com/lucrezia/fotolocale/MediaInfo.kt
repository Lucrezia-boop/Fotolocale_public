package com.lucrezia.fotolocale

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Deep technical readout for one media item: container, tracks, codecs,
 * bitrates, frame rate, camera metadata. All probing runs on-device from the
 * bytes themselves (MediaExtractor, MediaMetadataRetriever, Exif); nothing is
 * trusted from the MediaStore row alone except as a fallback.
 */
object MediaInfo {

    private fun prettyCodec(mime: String): String = when {
        mime.contains("avc") -> "H.264 (AVC)"
        mime.contains("hevc") || mime.contains("dolby-vision") -> "H.265 (HEVC)"
        mime.contains("av01") -> "AV1"
        mime.contains("vp9") -> "VP9"
        mime.contains("vp8") -> "VP8"
        mime.contains("mpeg4") -> "MPEG-4 Part 2"
        mime.contains("3gpp") && mime.startsWith("video") -> "H.263"
        mime.contains("mp4a") -> "AAC"
        mime == "audio/mpeg" -> "MP3"
        mime.contains("opus") -> "Opus"
        mime.contains("vorbis") -> "Vorbis"
        mime.contains("flac") -> "FLAC"
        mime.contains("raw") -> "PCM"
        mime.contains("ac3") && mime.contains("eac3") -> "E-AC-3"
        mime.contains("eac3") -> "E-AC-3 (Dolby Digital Plus)"
        mime.contains("ac3") -> "AC-3 (Dolby Digital)"
        mime.contains("amr") -> "AMR"
        else -> mime.substringAfter('/').uppercase(Locale.US)
    }

    private fun container(mime: String, name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return when {
            mime.contains("mp4") || ext == "mp4" || ext == "m4v" -> "MP4"
            mime.contains("webm") || ext == "webm" -> "WebM"
            mime.contains("matroska") || ext == "mkv" -> "Matroska (MKV)"
            mime.contains("3gpp") || ext == "3gp" -> "3GP"
            mime.contains("avi") || ext == "avi" -> "AVI"
            mime.contains("quicktime") || ext == "mov" -> "QuickTime (MOV)"
            else -> ext.uppercase(Locale.US).ifBlank { mime }
        }
    }

    private fun gcd(a: Long, b: Long): Long = if (b == 0L) a else gcd(b, a % b)

    private fun aspect(w: Int, h: Int): String {
        if (w <= 0 || h <= 0) return ""
        val g = gcd(w.toLong(), h.toLong())
        val rw = w / g
        val rh = h / g
        return if (rw <= 100 && rh <= 100) "$rw:$rh"
        else String.format(Locale.US, "%.2f:1", w.toDouble() / h)
    }

    private fun bitrateLabel(bps: Long): String = when {
        bps >= 1_000_000L -> String.format(Locale.US, "%.2f Mbps", bps / 1_000_000.0)
        bps >= 1_000L -> String.format(Locale.US, "%.0f kbps", bps / 1_000.0)
        else -> "$bps bps"
    }

    private fun fullDuration(ms: Long): String {
        val h = ms / 3_600_000
        val m = (ms % 3_600_000) / 60_000
        val s = (ms % 60_000) / 1000.0
        return if (h > 0) String.format(Locale.US, "%d:%02d:%06.3f", h, m, s)
        else String.format(Locale.US, "%d:%06.3f", m, s)
    }

    private fun MutableList<Pair<String, String>>.row(label: String, value: String?) {
        if (!value.isNullOrBlank()) add(label to value)
    }

    /** Blocking; call on Dispatchers.IO. */
    fun probe(context: Context, m: MediaItem): List<Pair<String, String>> {
        val rows = ArrayList<Pair<String, String>>()
        val kind = when {
            m.isVideo -> "Video"
            m.isGif -> "GIF"
            else -> "Photo"
        }
        rows.row("Name", m.name)
        rows.row(
            "Location",
            if (m.isPrivate) "Vault (hidden, app-private storage)"
            else m.relPath.ifBlank { m.bucket }
        )
        rows.row("Type", "$kind \u00B7 ${m.mime}")

        // Real pixel dimensions: decode bounds for images, extractor for video.
        var w = m.width
        var h = m.height
        if (!m.isVideo && (w <= 0 || h <= 0)) {
            try {
                context.contentResolver.openInputStream(m.uri)?.use { input ->
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeStream(input, null, opts)
                    if (opts.outWidth > 0) {
                        w = opts.outWidth
                        h = opts.outHeight
                    }
                }
            } catch (e: Exception) {
            }
        }

        rows.row("File size", "${formatSize(m.size)} (${String.format(Locale.US, "%,d", m.size)} bytes)")
        rows.row(
            "Date added",
            SimpleDateFormat("d MMM yyyy, HH:mm:ss", Locale.getDefault())
                .format(Date(m.dateAddedSec * 1000L))
        )

        if (m.isVideo) {
            probeVideo(context, m, rows)
        } else {
            rows.row(
                "Dimensions",
                if (w > 0) "$w \u00D7 $h px \u00B7 " +
                    String.format(Locale.US, "%.1f MP", w.toLong() * h / 1_000_000.0) +
                    (aspect(w, h).takeIf { it.isNotBlank() }?.let { " \u00B7 $it" } ?: "")
                else null
            )
            if (!m.isGif) probeExif(context, m, rows)
        }
        return rows
    }

    private fun probeVideo(context: Context, m: MediaItem, rows: MutableList<Pair<String, String>>) {
        var vMime: String? = null
        var aMime: String? = null
        var vW = m.width
        var vH = m.height
        var vBitrate = -1L
        var aBitrate = -1L
        var fps = -1f
        var sampleRate = -1
        var channels = -1
        var durationMs = m.durationMs

        val extractor = MediaExtractor()
        try {
            if (m.uri.scheme == "content") {
                extractor.setDataSource(context, m.uri, null)
            } else {
                extractor.setDataSource(m.uri.path ?: "")
            }
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video") && vMime == null) {
                    vMime = mime
                    if (f.containsKey(MediaFormat.KEY_WIDTH)) vW = f.getInteger(MediaFormat.KEY_WIDTH)
                    if (f.containsKey(MediaFormat.KEY_HEIGHT)) vH = f.getInteger(MediaFormat.KEY_HEIGHT)
                    if (f.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        vBitrate = f.getInteger(MediaFormat.KEY_BIT_RATE).toLong()
                    }
                    if (f.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        fps = try {
                            f.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
                        } catch (e: Exception) {
                            try { f.getFloat(MediaFormat.KEY_FRAME_RATE) } catch (e2: Exception) { -1f }
                        }
                    }
                    if (durationMs <= 0 && f.containsKey(MediaFormat.KEY_DURATION)) {
                        durationMs = f.getLong(MediaFormat.KEY_DURATION) / 1000L
                    }
                } else if (mime.startsWith("audio") && aMime == null) {
                    aMime = mime
                    if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }
                    if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    if (f.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        aBitrate = f.getInteger(MediaFormat.KEY_BIT_RATE).toLong()
                    }
                }
            }
        } catch (e: Exception) {
        } finally {
            try { extractor.release() } catch (e: Exception) { }
        }

        // Retriever fills the gaps: rotation, precise fps from frame count,
        // overall bitrate as written in the container.
        var rotation = 0
        var overallBitrate = -1L
        try {
            val mmr = MediaMetadataRetriever()
            if (m.uri.scheme == "content") mmr.setDataSource(context, m.uri)
            else mmr.setDataSource(m.uri.path)
            rotation = mmr.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
            )?.toIntOrNull() ?: 0
            overallBitrate = mmr.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_BITRATE
            )?.toLongOrNull() ?: -1L
            if (durationMs <= 0) {
                durationMs = mmr.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION
                )?.toLongOrNull() ?: 0L
            }
            val frames = mmr.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT
            )?.toLongOrNull() ?: -1L
            if (frames > 0 && durationMs > 0) {
                fps = (frames * 1000.0 / durationMs).toFloat()
            } else if (fps <= 0f) {
                fps = mmr.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE
                )?.toFloatOrNull() ?: -1f
            }
            mmr.release()
        } catch (e: Exception) {
        }
        if (overallBitrate <= 0 && durationMs > 0) {
            overallBitrate = m.size * 8000L / durationMs
        }

        rows.row("Container", container(m.mime, m.name))
        rows.row("Duration", if (durationMs > 0) fullDuration(durationMs) else null)
        rows.row(
            "Dimensions",
            if (vW > 0) "$vW \u00D7 $vH px \u00B7 " +
                String.format(Locale.US, "%.1f MP", vW.toLong() * vH / 1_000_000.0) +
                (aspect(vW, vH).takeIf { it.isNotBlank() }?.let { " \u00B7 $it" } ?: "")
            else null
        )
        if (rotation != 0) rows.row("Rotation", "$rotation\u00B0")
        rows.row("Overall bitrate", if (overallBitrate > 0) bitrateLabel(overallBitrate) else null)
        rows.row("Video codec", vMime?.let { prettyCodec(it) })
        rows.row("Video bitrate", if (vBitrate > 0) bitrateLabel(vBitrate) else null)
        rows.row(
            "Frame rate",
            if (fps > 0f) String.format(Locale.US, "%.2f fps", fps) else null
        )
        if (aMime != null) {
            rows.row("Audio codec", prettyCodec(aMime))
            rows.row(
                "Audio format",
                buildString {
                    if (sampleRate > 0) append(String.format(Locale.US, "%.1f kHz", sampleRate / 1000.0))
                    if (channels > 0) {
                        if (isNotEmpty()) append(" \u00B7 ")
                        append(
                            when (channels) {
                                1 -> "mono"
                                2 -> "stereo"
                                else -> "$channels channels"
                            }
                        )
                    }
                }.ifBlank { null }
            )
            rows.row("Audio bitrate", if (aBitrate > 0) bitrateLabel(aBitrate) else null)
        } else {
            rows.row("Audio", "no audio track")
        }
    }

    private fun probeExif(context: Context, m: MediaItem, rows: MutableList<Pair<String, String>>) {
        try {
            val exif = if (m.uri.scheme == "content") {
                context.contentResolver.openInputStream(m.uri)?.use { ExifInterface(it) }
            } else {
                m.uri.path?.let { ExifInterface(it) }
            } ?: return

            val make = exif.getAttribute(ExifInterface.TAG_MAKE)?.trim()
            val model = exif.getAttribute(ExifInterface.TAG_MODEL)?.trim()
            val camera = listOfNotNull(make, model?.takeIf { it != make })
                .joinToString(" ").ifBlank { null }
            rows.row("Camera", camera)
            rows.row("Taken", exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))

            val exposure = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, -1.0)
            if (exposure > 0) {
                rows.row(
                    "Exposure",
                    if (exposure < 1.0) "1/${Math.round(1.0 / exposure)} s"
                    else String.format(Locale.US, "%.1f s", exposure)
                )
            }
            val fNum = exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, -1.0)
            if (fNum > 0) rows.row("Aperture", String.format(Locale.US, "f/%.1f", fNum))
            exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)?.let {
                rows.row("ISO", it)
            }
            val focal = exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, -1.0)
            if (focal > 0) rows.row("Focal length", String.format(Locale.US, "%.1f mm", focal))
        } catch (e: Exception) {
        }
    }
}

@Composable
fun MediaInfoDialog(item: MediaItem, onDismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var rows by remember(item.id) { mutableStateOf<List<Pair<String, String>>?>(null) }
    LaunchedEffect(item.id) {
        rows = withContext(Dispatchers.IO) {
            try {
                MediaInfo.probe(context, item)
            } catch (e: Exception) {
                listOf("Name" to item.name, "Info" to "Could not read details")
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Media info") },
        text = {
            val r = rows
            if (r == null) {
                CircularProgressIndicator(Modifier.padding(16.dp))
            } else {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    r.forEach { (label, value) ->
                        Text(
                            label,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                        Text(value, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}
