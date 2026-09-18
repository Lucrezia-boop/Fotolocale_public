package com.lucrezia.fotolocale

import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Video editing engine. The same adjustments as photos, applied to every
 * frame, plus trim. Runs entirely on MediaCodec byte buffers:
 *
 *   extractor -> H.26x decoder -> YUV planes -> per-plane lookup tables
 *   (brightness/contrast on luma, saturation/tints on chroma) + crop as a
 *   plane sub-rectangle -> H.264 encoder -> MP4 muxer.
 *
 * Rotation costs nothing: it is written as MP4 orientation metadata, which
 * every player honors, so pixels are never resampled for it. Audio is copied
 * through untouched when the source is already AAC, or transcoded to AAC
 * otherwise. Output is always MP4 (H.264 + AAC), the same compatibility
 * choice as the photo editor's JPEG.
 *
 * Speed: a permanent 1/16x to 16x retime. When nothing touches the pixels
 * (no crop, no color, no trim) and the clip is slowed down, the compressed
 * frames are copied as they are with stretched timestamps: zero quality
 * loss, and fast. Anything else goes through the decode/encode path, where
 * speed-ups keep one frame per output slot (capped at 60 fps) and the
 * encoder gets at least the source's bits per frame. Audio is time-stretched
 * with its pitch kept (WSOLA, see AudioStretch.kt).
 */
data class VideoEditSpec(
    val startUs: Long,
    val endUs: Long,
    /** Crop in normalized display coordinates (after all rotation). */
    val cropL: Float,
    val cropT: Float,
    val cropR: Float,
    val cropB: Float,
    /** Extra user rotation in quarter turns, on top of the source's own. */
    val rotateQuarters: Int,
    val params: ColorParams,
    /** Playback speed baked into the file: 2 = twice as fast, 0.25 = 4x slower. */
    val speed: Float = 1f,
    val keepAudio: Boolean = true,
    /** The cut spans the whole clip, which allows the lossless slow-down path. */
    val untrimmed: Boolean = false
) {
    val hasCrop: Boolean
        get() = cropL > 0.001f || cropT > 0.001f || cropR < 0.999f || cropB < 0.999f
}

data class VideoEditResult(val width: Int, val height: Int, val durationMs: Long)

/**
 * The photo pipeline is an RGB color matrix; video frames arrive as YUV.
 * These tables reproduce the same adjustments in YUV space: contrast and
 * brightness act on luma around the same mid pivot, saturation scales chroma
 * around neutral, and each filter becomes a luma curve plus a chroma tint.
 */
private class YuvLut(p: ColorParams) {
    val y = ByteArray(256)
    val u = ByteArray(256)
    val v = ByteArray(256)
    val identity: Boolean = p == ColorParams()

    init {
        var gain = 1f
        var off = 0f
        var sat = p.saturation
        var offU = 0f
        var offV = 0f
        when (p.filter) {
            FilterType.NONE -> Unit
            FilterType.MONO -> sat = 0f
            FilterType.SEPIA -> {
                sat = 0f; offU = -14f; offV = 16f; off += 10f
            }
            FilterType.VIVID -> {
                sat *= 1.35f; gain *= 1.08f; off += 128f * (1f - 1.08f)
            }
            FilterType.WARM -> {
                offU = -6f; offV = 8f; off += 3f
            }
            FilterType.COOL -> {
                offU = 8f; offV = -3f; off -= 2f
            }
            FilterType.FADE -> {
                gain *= 0.85f; off += 128f * 0.15f + 16f
            }
        }
        gain *= p.contrast
        off = off * p.contrast + 128f * (1f - p.contrast) + p.brightness

        fun clampByte(f: Float): Byte = f.roundToInt().coerceIn(0, 255).toByte()
        for (i in 0..255) {
            y[i] = clampByte(i * gain + off)
            u[i] = clampByte(128f + sat * (i - 128) + offU)
            v[i] = clampByte(128f + sat * (i - 128) + offV)
        }
    }
}

/**
 * Maps a crop rectangle from normalized display space (what the user drew on
 * the upright preview) back to normalized decoder-buffer space, undoing the
 * total clockwise display rotation.
 */
private fun mapRectToBuffer(
    l: Float, t: Float, r: Float, b: Float, totalRotationDeg: Int
): FloatArray = when (((totalRotationDeg % 360) + 360) % 360) {
    90 -> floatArrayOf(t, 1f - r, b, 1f - l)
    180 -> floatArrayOf(1f - r, 1f - b, 1f - l, 1f - t)
    270 -> floatArrayOf(1f - b, l, 1f - t, r)
    else -> floatArrayOf(l, t, r, b)
}

/** One transformed plane row copy honoring both sides' strides. */
private fun transformPlane(
    src: Image.Plane, srcLeft: Int, srcTop: Int,
    dst: Image.Plane, w: Int, h: Int,
    lut: ByteArray, tmp: ByteArray
) {
    val sb = src.buffer
    val db = dst.buffer
    val sps = src.pixelStride
    val srs = src.rowStride
    val dps = dst.pixelStride
    val drs = dst.rowStride
    for (row in 0 until h) {
        val sBase = (srcTop + row) * srs + srcLeft * sps
        if (sps == 1) {
            sb.position(sBase)
            sb.get(tmp, 0, w)
        } else {
            val need = ((w - 1) * sps + 1).coerceAtMost(sb.limit() - sBase)
            sb.position(sBase)
            sb.get(tmp, 0, need)
            var si = 0
            for (i in 0 until w) {
                tmp[i] = tmp[si]
                si += sps
            }
        }
        for (i in 0 until w) tmp[i] = lut[tmp[i].toInt() and 0xFF]
        if (dps == 1) {
            db.position(row * drs)
            db.put(tmp, 0, w)
        } else {
            var di = row * drs
            for (i in 0 until w) {
                db.put(di, tmp[i])
                di += dps
            }
        }
    }
}

private fun sourceRotation(format: MediaFormat): Int = try {
    if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
} catch (e: Exception) {
    0
}

private fun setDataSource(extractor: MediaExtractor, context: Context, uri: Uri) {
    if (uri.scheme == "content") extractor.setDataSource(context, uri, null)
    else extractor.setDataSource(uri.path ?: throw IllegalArgumentException("bad uri"))
}

private fun sourceFpsExact(format: MediaFormat): Double = try {
    when {
        !format.containsKey(MediaFormat.KEY_FRAME_RATE) -> 30.0
        else -> try {
            format.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble()
        } catch (e: Exception) {
            format.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble()
        }
    }.coerceIn(1.0, 240.0)
} catch (e: Exception) {
    30.0
}

/** Best estimate of the source video stream's bitrate, or 0 when unknown. */
private fun sourceVideoBitrate(
    context: Context,
    uri: Uri,
    vFormat: MediaFormat,
    aFormat: MediaFormat?
): Long {
    try {
        if (vFormat.containsKey(MediaFormat.KEY_BIT_RATE)) {
            val b = vFormat.getInteger(MediaFormat.KEY_BIT_RATE).toLong()
            if (b > 0) return b
        }
    } catch (e: Exception) {
    }
    return try {
        val mmr = MediaMetadataRetriever()
        if (uri.scheme == "content") mmr.setDataSource(context, uri) else mmr.setDataSource(uri.path)
        val total = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
        mmr.release()
        val audio = try {
            if (aFormat != null && aFormat.containsKey(MediaFormat.KEY_BIT_RATE))
                aFormat.getInteger(MediaFormat.KEY_BIT_RATE).toLong() else 192_000L
        } catch (e: Exception) {
            192_000L
        }
        (total - audio).coerceAtLeast(0L)
    } catch (e: Exception) {
        0L
    }
}

/**
 * Encoder bitrate aimed at keeping quality, not at saving space: at least
 * 0.25 bits per pixel per frame (above what phone cameras record at) and
 * never less than the source spends per frame on the same area. Speed-ups
 * that skip source frames get more per frame, since each kept frame differs
 * more from the last and inter-frame prediction helps less.
 */
private fun chooseBitrate(
    outW: Int, outH: Int, frameW: Int, frameH: Int,
    outFps: Double, srcFps: Double, speed: Double,
    srcBitrate: Long, caps: MediaCodecInfo.CodecCapabilities?
): Int {
    val pixels = outW.toDouble() * outH
    val areaRatio = pixels / (frameW.toDouble() * frameH).coerceAtLeast(1.0)
    val srcBitsPerFrame = if (srcBitrate > 0) srcBitrate / srcFps * areaRatio else 0.0
    var bitsPerFrame = max(pixels * 0.25, srcBitsPerFrame)
    if (speed > 1.0) bitsPerFrame *= sqrt((srcFps * speed / outFps).coerceIn(1.0, 16.0))
    val upper = try {
        caps?.videoCapabilities?.bitrateRange?.upper ?: 60_000_000
    } catch (e: Exception) {
        60_000_000
    }
    val cap = min(upper, 120_000_000).toDouble().coerceAtLeast(2_000_000.0)
    return (bitsPerFrame * outFps).coerceIn(2_000_000.0, cap).toInt()
}

/**
 * Configures the H.264 encoder with High profile and VBR where the device
 * offers them (better quality per bit than the Baseline default), falling
 * back to the plain configuration if the codec rejects the tuned one.
 */
private fun configureVideoEncoder(
    enc: MediaCodec, w: Int, h: Int, fps: Double, bitrate: Int,
    caps: MediaCodecInfo.CodecCapabilities?
) {
    fun plain() = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
        setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        )
        setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        setInteger(MediaFormat.KEY_FRAME_RATE, fps.roundToInt().coerceAtLeast(1))
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
    }
    val tuned = plain().apply {
        try {
            if (caps?.encoderCapabilities?.isBitrateModeSupported(
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                ) == true
            ) {
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                )
            }
            val high = caps?.profileLevels
                ?.filter { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh }
                ?.maxByOrNull { it.level }
            if (high != null) {
                setInteger(MediaFormat.KEY_PROFILE, high.profile)
                setInteger(MediaFormat.KEY_LEVEL, high.level)
            }
        } catch (e: Exception) {
        }
    }
    try {
        enc.configure(tuned, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    } catch (e: Exception) {
        enc.reset()
        enc.configure(plain(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    }
}

/** Where the output's audio comes from: the source itself or a rendered temp file. */
private class AudioPlan(
    val uri: Uri,
    val track: Int,
    val startUs: Long,
    val endUs: Long,
    val format: MediaFormat
)

private fun planFromFile(file: File): AudioPlan? = try {
    val ex = MediaExtractor()
    ex.setDataSource(file.absolutePath)
    val f = if (ex.trackCount > 0) ex.getTrackFormat(0) else null
    ex.release()
    f?.let { AudioPlan(Uri.fromFile(file), 0, 0L, Long.MAX_VALUE, it) }
} catch (e: Exception) {
    null
}

/** Share of the progress bar given to audio rendering when it has to run. */
private const val AUDIO_SHARE = 0.2f

object VideoEdit {

    /**
     * Renders [spec] applied to [srcUri] into [outFile] (MP4). Blocking; run
     * on a background dispatcher. Returns null on failure or cancellation.
     */
    fun transcode(
        context: Context,
        srcUri: Uri,
        spec: VideoEditSpec,
        outFile: File,
        cancel: AtomicBoolean,
        onProgress: (Float) -> Unit
    ): VideoEditResult? {
        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var audioTemp: File? = null
        try {
            extractor = MediaExtractor()
            setDataSource(extractor, context, srcUri)
            var videoTrack = -1
            var audioTrack = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoTrack < 0) videoTrack = i
                if (mime.startsWith("audio/") && audioTrack < 0) audioTrack = i
            }
            if (videoTrack < 0) return null
            val vFormat = extractor.getTrackFormat(videoTrack)
            val vMime = vFormat.getString(MediaFormat.KEY_MIME)!!
            val srcRot = sourceRotation(vFormat)
            val frameW = vFormat.getInteger(MediaFormat.KEY_WIDTH)
            val frameH = vFormat.getInteger(MediaFormat.KEY_HEIGHT)

            // Crop rectangle in buffer space, even-aligned for 4:2:0 chroma.
            val totalRot = (srcRot + spec.rotateQuarters * 90) % 360
            val m = mapRectToBuffer(spec.cropL, spec.cropT, spec.cropR, spec.cropB, totalRot)
            var cropX = ((m[0] * frameW).toInt() / 2) * 2
            var cropY = ((m[1] * frameH).toInt() / 2) * 2
            var outW = (((m[2] - m[0]) * frameW).toInt() / 2) * 2
            var outH = (((m[3] - m[1]) * frameH).toInt() / 2) * 2
            cropX = cropX.coerceIn(0, frameW - 2)
            cropY = cropY.coerceIn(0, frameH - 2)
            outW = outW.coerceIn(2, frameW - cropX)
            outH = outH.coerceIn(2, frameH - cropY)

            val lut = YuvLut(spec.params)
            val startUs = spec.startUs.coerceAtLeast(0L)
            val endUs = spec.endUs
            val spanUs = (endUs - startUs).coerceAtLeast(100_000L)

            val speed = spec.speed.toDouble().coerceIn(1.0 / 16.0, 16.0)
            val speedChanged = abs(speed - 1.0) > 1e-4
            val rotation = ((totalRot % 360) + 360) % 360
            val aFormat = if (audioTrack >= 0) extractor.getTrackFormat(audioTrack) else null

            // Audio source for the output. Untouched AAC at normal speed is
            // copied straight from the source; anything else (a speed change,
            // or a codec MP4 players handle poorly) is rendered to a temporary
            // AAC file first, streaming, so memory stays flat however long the
            // result. Its final format must be known before the muxer starts.
            val audioPlan: AudioPlan? = when {
                !spec.keepAudio || aFormat == null -> null
                !speedChanged && aFormat.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC ->
                    AudioPlan(srcUri, audioTrack, startUs, endUs, aFormat)
                else -> {
                    val tmp = File(context.cacheDir, "vedit_audio_${System.nanoTime()}.m4a")
                    audioTemp = tmp
                    val ok = renderAudioToFile(
                        context, srcUri, audioTrack, startUs, endUs, speed, tmp, cancel
                    ) { p -> onProgress(p * AUDIO_SHARE) }
                    if (ok) planFromFile(tmp) else null
                }
            }
            if (cancel.get()) return null
            val videoBase = if (audioTemp != null) AUDIO_SHARE else 0f
            val videoProgress: (Float) -> Unit = { p -> onProgress(videoBase + (1f - videoBase) * p) }

            // Lossless path: slowing down (or only rotating) a whole clip with
            // no pixel edits needs no re-encode at all.
            if (speed <= 1.0 && lut.identity && !spec.hasCrop && spec.untrimmed) {
                val r = remuxRetimed(
                    context, srcUri, videoTrack, vFormat, rotation, speed,
                    audioPlan, outFile, cancel, videoProgress
                )
                if (r != null || cancel.get()) return r
                // The container refused this codec: fall back to re-encoding.
                outFile.delete()
            }

            // Video codecs.
            decoder = MediaCodec.createDecoderByType(vMime)
            decoder.configure(vFormat, null, null, 0)
            decoder.start()

            val srcFps = sourceFpsExact(vFormat)
            val retimer = FrameRetimer(speed, srcFps)
            val outFps = retimer.outFps.coerceAtLeast(0.5)
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val encCaps = try {
                encoder.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            } catch (e: Exception) {
                null
            }
            val bitrate = chooseBitrate(
                outW, outH, frameW, frameH, outFps, srcFps, speed,
                sourceVideoBitrate(context, srcUri, vFormat, aFormat), encCaps
            )
            configureVideoEncoder(encoder, outW, outH, outFps, bitrate, encCaps)
            encoder.start()

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(rotation)

            extractor.selectTrack(videoTrack)
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            var muxVideoTrack = -1
            var muxAudioTrack = -1
            var muxerStarted = false
            var inputDone = false
            var decodeDone = false
            var encodeDone = false
            var firstPtsUs = -1L
            var lastOutPtsUs = -1L
            var framesOut = 0
            val estFrames = (spanUs / speed * outFps / 1_000_000.0).coerceAtLeast(1.0).toFloat()
            val info = MediaCodec.BufferInfo()
            val tmpRow = ByteArray((maxOf(frameW, outW) * 2) + 8)

            fun startMuxerIfReady() {
                if (!muxerStarted && muxVideoTrack >= 0 &&
                    (audioPlan == null || muxAudioTrack >= 0)
                ) {
                    muxer!!.start()
                    muxerStarted = true
                }
            }

            while (!encodeDone) {
                if (cancel.get()) return null

                // Feed the decoder.
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(0)
                    if (inIdx >= 0) {
                        val buf = decoder.getInputBuffer(inIdx)!!
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0 || extractor.sampleTime > endUs + 500_000L) {
                            decoder.queueInputBuffer(
                                inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                // Drain the decoder, transform, feed the encoder.
                if (!decodeDone) {
                    val outIdx = decoder.dequeueOutputBuffer(info, 10_000)
                    if (outIdx >= 0) {
                        val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val pts = info.presentationTimeUs
                        val inRange = !eos && info.size > 0 && pts >= startUs && pts <= endUs
                        // Where this frame lands after the speed change; null
                        // means a speed-up leaves it out.
                        val outPts = if (inRange) retimer.map(pts - startUs) ?: -1L else -1L
                        val take = outPts >= 0L
                        if (take) {
                            val image = decoder.getOutputImage(outIdx)
                            if (image != null) {
                                // Wait for an encoder slot, draining its output meanwhile.
                                var encIn = -1
                                while (encIn < 0) {
                                    encIn = encoder.dequeueInputBuffer(10_000)
                                    if (encIn < 0) {
                                        drainEncoder@ while (true) {
                                            val st = drainEncoderOnce(
                                                encoder, muxer, info2 = MediaCodec.BufferInfo(),
                                                getTrack = { muxVideoTrack },
                                                setTrack = {
                                                    muxVideoTrack = it
                                                    if (audioPlan != null) {
                                                        muxAudioTrack = muxer!!.addTrack(audioPlan.format)
                                                    }
                                                    startMuxerIfReady()
                                                },
                                                muxerStarted = { muxerStarted },
                                                rebase = { p ->
                                                    var np = p
                                                    if (firstPtsUs < 0) firstPtsUs = np
                                                    np -= firstPtsUs
                                                    if (np <= lastOutPtsUs) np = lastOutPtsUs + 1
                                                    lastOutPtsUs = np
                                                    np
                                                },
                                                onFrame = {
                                                    framesOut++
                                                    videoProgress((framesOut / estFrames).coerceIn(0f, 0.98f))
                                                }
                                            )
                                            if (st != DrainState.WROTE) break@drainEncoder
                                        }
                                        if (cancel.get()) return null
                                    }
                                }
                                val encImage = encoder.getInputImage(encIn)!!
                                val base = image.cropRect
                                transformPlane(
                                    image.planes[0], base.left + cropX, base.top + cropY,
                                    encImage.planes[0], outW, outH, lut.y, tmpRow
                                )
                                transformPlane(
                                    image.planes[1], (base.left + cropX) / 2, (base.top + cropY) / 2,
                                    encImage.planes[1], outW / 2, outH / 2, lut.u, tmpRow
                                )
                                transformPlane(
                                    image.planes[2], (base.left + cropX) / 2, (base.top + cropY) / 2,
                                    encImage.planes[2], outW / 2, outH / 2, lut.v, tmpRow
                                )
                                image.close()
                                encoder.queueInputBuffer(encIn, 0, outW * outH * 3 / 2, outPts, 0)
                            }
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                        if (eos || (!eos && info.size > 0 && pts > endUs)) {
                            decodeDone = true
                            // Flush the encoder, draining its output while
                            // waiting so a full codec cannot deadlock.
                            var eosIn = -1
                            while (eosIn < 0) {
                                eosIn = encoder.dequeueInputBuffer(10_000)
                                if (eosIn < 0) {
                                    while (true) {
                                        val st = drainEncoderOnce(
                                            encoder, muxer, info2 = MediaCodec.BufferInfo(),
                                            getTrack = { muxVideoTrack },
                                            setTrack = {
                                                muxVideoTrack = it
                                                if (audioPlan != null) {
                                                    muxAudioTrack = muxer!!.addTrack(audioPlan.format)
                                                }
                                                startMuxerIfReady()
                                            },
                                            muxerStarted = { muxerStarted },
                                            rebase = { p ->
                                                var np = p
                                                if (firstPtsUs < 0) firstPtsUs = np
                                                np -= firstPtsUs
                                                if (np <= lastOutPtsUs) np = lastOutPtsUs + 1
                                                lastOutPtsUs = np
                                                np
                                            },
                                            onFrame = {
                                                framesOut++
                                                videoProgress((framesOut / estFrames).coerceIn(0f, 0.98f))
                                            }
                                        )
                                        if (st != DrainState.WROTE) break
                                    }
                                }
                                if (cancel.get()) return null
                            }
                            encoder.queueInputBuffer(
                                eosIn, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                        }
                    }
                }

                // Drain the encoder into the muxer.
                while (true) {
                    val st = drainEncoderOnce(
                        encoder, muxer, info2 = MediaCodec.BufferInfo(),
                        getTrack = { muxVideoTrack },
                        setTrack = {
                            muxVideoTrack = it
                            if (audioPlan != null) {
                                muxAudioTrack = muxer!!.addTrack(audioPlan.format)
                            }
                            startMuxerIfReady()
                        },
                        muxerStarted = { muxerStarted },
                        rebase = { p ->
                            var np = p
                            if (firstPtsUs < 0) firstPtsUs = np
                            np -= firstPtsUs
                            if (np <= lastOutPtsUs) np = lastOutPtsUs + 1
                            lastOutPtsUs = np
                            np
                        },
                        onFrame = {
                            framesOut++
                            videoProgress((framesOut / estFrames).coerceIn(0f, 0.98f))
                        }
                    )
                    if (st == DrainState.EOS) {
                        encodeDone = true
                        break
                    }
                    if (st != DrainState.WROTE) break
                }
            }

            // Audio second pass.
            if (muxerStarted && muxAudioTrack >= 0 && audioPlan != null) {
                writeAudioPassthrough(
                    context, audioPlan.uri, audioPlan.track, muxer, muxAudioTrack,
                    audioPlan.startUs, audioPlan.endUs, cancel
                )
                if (cancel.get()) return null
            }

            onProgress(1f)
            val durMs = ((lastOutPtsUs.coerceAtLeast(0)) / 1000L)
            return VideoEditResult(outW, outH, durMs)
        } catch (e: Exception) {
            return null
        } finally {
            try { decoder?.stop(); decoder?.release() } catch (e: Exception) { }
            try { encoder?.stop(); encoder?.release() } catch (e: Exception) { }
            try { muxer?.stop() } catch (e: Exception) { }
            try { muxer?.release() } catch (e: Exception) { }
            try { extractor?.release() } catch (e: Exception) { }
            audioTemp?.delete()
            if (cancel.get()) outFile.delete()
        }
    }

    private enum class DrainState { WROTE, IDLE, EOS }

    private fun drainEncoderOnce(
        encoder: MediaCodec,
        muxer: MediaMuxer,
        info2: MediaCodec.BufferInfo,
        getTrack: () -> Int,
        setTrack: (Int) -> Unit,
        muxerStarted: () -> Boolean,
        rebase: (Long) -> Long,
        onFrame: () -> Unit
    ): DrainState {
        val idx = encoder.dequeueOutputBuffer(info2, 0)
        return when {
            idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                if (getTrack() < 0) setTrack(muxer.addTrack(encoder.outputFormat))
                DrainState.WROTE
            }
            idx >= 0 -> {
                val eos = (info2.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                val cfg = (info2.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (info2.size > 0 && !cfg && muxerStarted()) {
                    val buf = encoder.getOutputBuffer(idx)!!
                    buf.position(info2.offset)
                    buf.limit(info2.offset + info2.size)
                    info2.presentationTimeUs = rebase(info2.presentationTimeUs)
                    muxer.writeSampleData(getTrack(), buf, info2)
                    onFrame()
                }
                encoder.releaseOutputBuffer(idx, false)
                if (eos) DrainState.EOS else DrainState.WROTE
            }
            else -> DrainState.IDLE
        }
    }

    private fun writeAudioPassthrough(
        context: Context,
        srcUri: Uri,
        audioTrack: Int,
        muxer: MediaMuxer,
        muxTrack: Int,
        startUs: Long,
        endUs: Long,
        cancel: AtomicBoolean
    ) {
        val ex = MediaExtractor()
        try {
            setDataSource(ex, context, srcUri)
            ex.selectTrack(audioTrack)
            ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val buf = ByteBuffer.allocate(512 * 1024)
            val bi = MediaCodec.BufferInfo()
            var last = -1L
            while (!cancel.get()) {
                val n = ex.readSampleData(buf, 0)
                if (n < 0) break
                val t = ex.sampleTime
                if (t > endUs) break
                if (t >= startUs) {
                    var pts = t - startUs
                    if (pts <= last) pts = last + 1
                    last = pts
                    bi.set(
                        0, n, pts,
                        if ((ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0)
                            MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    )
                    muxer.writeSampleData(muxTrack, buf, bi)
                }
                ex.advance()
            }
        } catch (e: Exception) {
        } finally {
            try { ex.release() } catch (e: Exception) { }
        }
    }

    /**
     * Copies the compressed video frames untouched into a new MP4 with their
     * timestamps divided by [speed]: a slow-down with zero quality loss, and
     * at speed 1 a lossless rotate. Audio from [audio] is interleaved by
     * time. Returns null if the container cannot take this codec, so the
     * caller falls back to re-encoding.
     */
    private fun remuxRetimed(
        context: Context,
        srcUri: Uri,
        videoTrack: Int,
        vFormat: MediaFormat,
        rotation: Int,
        speed: Double,
        audio: AudioPlan?,
        outFile: File,
        cancel: AtomicBoolean,
        onProgress: (Float) -> Unit
    ): VideoEditResult? {
        val vex = MediaExtractor()
        var aex: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var started = false
        try {
            setDataSource(vex, context, srcUri)
            vex.selectTrack(videoTrack)
            vex.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(rotation)
            val vOut = muxer.addTrack(vFormat)
            var aOut = -1
            if (audio != null) {
                val ax = MediaExtractor()
                aex = ax
                setDataSource(ax, context, audio.uri)
                ax.selectTrack(audio.track)
                ax.seekTo(audio.startUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                aOut = muxer.addTrack(audio.format)
            }
            muxer.start()
            started = true

            val w = vFormat.getInteger(MediaFormat.KEY_WIDTH)
            val h = vFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val maxIn = try {
                if (vFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
                    vFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
            } catch (e: Exception) {
                0
            }
            val buf = ByteBuffer.allocateDirect(max(maxIn, max(w * h * 3 / 2, 2 shl 20)))
            val durUs = try {
                if (vFormat.containsKey(MediaFormat.KEY_DURATION)) vFormat.getLong(MediaFormat.KEY_DURATION) else 0L
            } catch (e: Exception) {
                0L
            }
            val info = MediaCodec.BufferInfo()
            var vBase = -1L
            var vLast = 0L
            var aLast = -1L
            var vDone = false
            var aDone = aex == null

            while (!vDone || !aDone) {
                if (cancel.get()) return null
                val vT = if (vDone) -1L else vex.sampleTime
                if (!vDone && vT < 0) vDone = true
                val ax = aex
                val aT = if (aDone || ax == null) -1L else ax.sampleTime
                if (!aDone && (aT < 0 || aT > audio!!.endUs)) aDone = true
                if (vDone && aDone) break

                val vOutPts = if (vDone) Long.MAX_VALUE
                else ((vT - (if (vBase < 0) vT else vBase)) / speed).roundToLong()
                val aOutPts = if (aDone) Long.MAX_VALUE else aT - audio!!.startUs

                if (!vDone && vOutPts <= aOutPts) {
                    val n = vex.readSampleData(buf, 0)
                    if (n < 0) {
                        vDone = true
                        continue
                    }
                    if (vBase < 0) vBase = vT
                    val pts = ((vT - vBase) / speed).roundToLong().coerceAtLeast(0L)
                    val flags = if ((vex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0)
                        MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    info.set(0, n, pts, flags)
                    muxer.writeSampleData(vOut, buf, info)
                    if (pts > vLast) vLast = pts
                    vex.advance()
                    if (durUs > 0) onProgress(((vT - vBase).toFloat() / durUs).coerceIn(0f, 0.99f))
                } else if (ax != null && !aDone) {
                    val n = ax.readSampleData(buf, 0)
                    if (n < 0) {
                        aDone = true
                        continue
                    }
                    var pts = aT - audio!!.startUs
                    if (pts < 0) {
                        ax.advance()
                        continue
                    }
                    if (pts <= aLast) pts = aLast + 1
                    aLast = pts
                    info.set(0, n, pts, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    muxer.writeSampleData(aOut, buf, info)
                    ax.advance()
                }
            }
            onProgress(1f)
            return VideoEditResult(w, h, vLast / 1000L)
        } catch (e: Exception) {
            return null
        } finally {
            if (started) try { muxer?.stop() } catch (e: Exception) { }
            try { muxer?.release() } catch (e: Exception) { }
            try { vex.release() } catch (e: Exception) { }
            try { aex?.release() } catch (e: Exception) { }
        }
    }

    /**
     * Decodes the source audio between [startUs] and [endUs], time-stretches
     * it to [speed] with its pitch kept, folds surround down to stereo, and
     * encodes AAC into [outFile]. Streams end to end, so a 16x slow-down of a
     * long clip never has to fit in memory. Returns false if there was no
     * usable audio or the device lacks a codec, in which case the video is
     * written without sound rather than failing.
     */
    private fun renderAudioToFile(
        context: Context,
        srcUri: Uri,
        audioTrack: Int,
        startUs: Long,
        endUs: Long,
        speed: Double,
        outFile: File,
        cancel: AtomicBoolean,
        onProgress: (Float) -> Unit
    ): Boolean {
        val ex = MediaExtractor()
        var dec: MediaCodec? = null
        var enc: MediaCodec? = null
        var mux: MediaMuxer? = null
        var muxStarted = false
        var muxStopped = false
        var ok = false
        try {
            setDataSource(ex, context, srcUri)
            val inFormat = ex.getTrackFormat(audioTrack)
            val inMime = inFormat.getString(MediaFormat.KEY_MIME) ?: return false
            ex.selectTrack(audioTrack)
            ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val decoder = MediaCodec.createDecoderByType(inMime)
            dec = decoder
            decoder.configure(inFormat, null, null, 0)
            decoder.start()
            val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            mux = muxer

            val spanUs = (endUs - startUs).coerceAtLeast(1L)
            val stretch = abs(speed - 1.0) > 1e-4
            var rate = 0
            var inCh = 0
            var outCh = 0
            var isFloat = false
            var stretcher: TimeStretcher? = null
            var fedFrames = 0L
            var muxTrack = -1
            val dInfo = MediaCodec.BufferInfo()
            val eInfo = MediaCodec.BufferInfo()
            var exDone = false
            var decDone = false
            var encDone = false
            var floats = FloatArray(0)
            var shorts = ShortArray(0)
            val stretched = FloatArray(16 * 1024)

            fun drainEnc(wait: Boolean) {
                val e = enc ?: return
                while (true) {
                    val idx = e.dequeueOutputBuffer(eInfo, if (wait) 10_000L else 0L)
                    when {
                        idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (muxTrack < 0) {
                                muxTrack = muxer.addTrack(e.outputFormat)
                                muxer.start()
                                muxStarted = true
                            }
                        }
                        idx >= 0 -> {
                            val eos = (eInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            val cfg = (eInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (eInfo.size > 0 && !cfg && muxStarted) {
                                val b = e.getOutputBuffer(idx)!!
                                b.position(eInfo.offset)
                                b.limit(eInfo.offset + eInfo.size)
                                muxer.writeSampleData(muxTrack, b, eInfo)
                            }
                            e.releaseOutputBuffer(idx, false)
                            if (eos) {
                                encDone = true
                                return
                            }
                        }
                        else -> return
                    }
                }
            }

            fun pushShorts(src: ShortArray, count: Int) {
                val e = enc ?: return
                var off = 0
                while (off < count) {
                    if (cancel.get()) return
                    val ei = e.dequeueInputBuffer(10_000)
                    if (ei < 0) {
                        drainEnc(false)
                        continue
                    }
                    val ib = e.getInputBuffer(ei)!!
                    ib.clear()
                    ib.order(ByteOrder.nativeOrder())
                    val sb = ib.asShortBuffer()
                    val n = min(count - off, sb.remaining() / outCh * outCh)
                    sb.put(src, off, n)
                    e.queueInputBuffer(ei, 0, n * 2, fedFrames * 1_000_000L / rate, 0)
                    fedFrames += (n / outCh).toLong()
                    off += n
                }
            }

            fun pushFloats(src: FloatArray, count: Int) {
                if (shorts.size < count) shorts = ShortArray(count)
                for (i in 0 until count) {
                    shorts[i] = (src[i] * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
                }
                pushShorts(shorts, count)
            }

            fun drainStretcher() {
                val st = stretcher ?: return
                while (st.available > 0) {
                    val c = st.read(stretched)
                    pushFloats(stretched, c)
                }
            }

            fun setupFrom(fmt: MediaFormat) {
                rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                inCh = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                isFloat = try {
                    fmt.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                } catch (e: Exception) {
                    false
                }
                outCh = inCh.coerceIn(1, 2)
                val ef = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, outCh).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, if (outCh == 1) 128_000 else 192_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
                }
                val e = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                enc = e
                e.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                e.start()
                if (stretch) stretcher = TimeStretcher(outCh, rate, speed)
            }

            while (!encDone) {
                if (cancel.get()) return false

                if (!exDone) {
                    val i = decoder.dequeueInputBuffer(0)
                    if (i >= 0) {
                        val b = decoder.getInputBuffer(i)!!
                        val n = ex.readSampleData(b, 0)
                        if (n < 0 || ex.sampleTime > endUs) {
                            decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            exDone = true
                        } else {
                            decoder.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }

                if (!decDone) {
                    val i = decoder.dequeueOutputBuffer(dInfo, 10_000)
                    if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (enc == null) setupFrom(decoder.outputFormat)
                    } else if (i >= 0) {
                        if (enc == null) setupFrom(decoder.outputFormat)
                        val eos = (dInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        var pastEnd = false
                        if (dInfo.size > 0) {
                            val bb = decoder.getOutputBuffer(i)!!
                            bb.position(dInfo.offset)
                            bb.limit(dInfo.offset + dInfo.size)
                            bb.order(ByteOrder.nativeOrder())
                            val sIn = if (isFloat) null else bb.asShortBuffer()
                            val fIn = if (isFloat) bb.asFloatBuffer() else null
                            fun rd(idx: Int): Float = if (fIn != null) fIn.get(idx) else sIn!!.get(idx) / 32768f

                            val frames = dInfo.size / (if (isFloat) 4 else 2) / inCh
                            val pts = dInfo.presentationTimeUs
                            // Sample-accurate cut at both ends of the trim.
                            val skip = if (pts < startUs)
                                ((startUs - pts) * rate / 1_000_000L).toInt().coerceIn(0, frames) else 0
                            val bufEndUs = pts + frames * 1_000_000L / rate
                            val stop = if (bufEndUs > endUs)
                                ((endUs - pts) * rate / 1_000_000L).toInt().coerceIn(0, frames) else frames
                            if (bufEndUs >= endUs) pastEnd = true
                            val use = (stop - skip).coerceAtLeast(0)
                            if (use > 0) {
                                val need = use * outCh
                                if (floats.size < need) floats = FloatArray(need)
                                for (f in 0 until use) {
                                    val b = (skip + f) * inCh
                                    if (inCh <= 2) {
                                        for (c in 0 until outCh) floats[f * outCh + c] = rd(b + c)
                                    } else {
                                        // Standard fold-down: centre and surrounds at -3 dB.
                                        val ctr = rd(b + 2) * 0.7071f
                                        var l = rd(b) + ctr
                                        var r = rd(b + 1) + ctr
                                        val norm = if (inCh >= 6) {
                                            l += rd(b + 4) * 0.7071f
                                            r += rd(b + 5) * 0.7071f
                                            1f / 2.4142f
                                        } else 1f / 1.7071f
                                        floats[f * 2] = l * norm
                                        floats[f * 2 + 1] = r * norm
                                    }
                                }
                                val st = stretcher
                                if (st != null) {
                                    st.write(floats, need)
                                    drainStretcher()
                                } else {
                                    pushFloats(floats, need)
                                }
                            }
                            onProgress(((pts - startUs).toFloat() / spanUs).coerceIn(0f, 1f))
                        }
                        decoder.releaseOutputBuffer(i, false)
                        if (eos || pastEnd) {
                            decDone = true
                            stretcher?.let {
                                it.endOfInput()
                                drainStretcher()
                            }
                            val e = enc
                            if (e == null) {
                                encDone = true
                            } else {
                                var qi = -1
                                while (qi < 0) {
                                    if (cancel.get()) return false
                                    qi = e.dequeueInputBuffer(10_000)
                                    if (qi < 0) drainEnc(false)
                                }
                                e.queueInputBuffer(
                                    qi, 0, 0, fedFrames * 1_000_000L / rate.coerceAtLeast(1),
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                            }
                        }
                    }
                }
                drainEnc(decDone)
            }
            if (muxStarted) {
                muxer.stop()
                muxStopped = true
            }
            ok = muxStarted && fedFrames > 0
            return ok
        } catch (e: Exception) {
            return false
        } finally {
            try { dec?.stop(); dec?.release() } catch (e: Exception) { }
            try { enc?.stop(); enc?.release() } catch (e: Exception) { }
            if (muxStarted && !muxStopped) try { mux?.stop() } catch (e: Exception) { }
            try { mux?.release() } catch (e: Exception) { }
            try { ex.release() } catch (e: Exception) { }
            if (!ok) outFile.delete()
        }
    }

    /** Saves a rendered edit as a new public video in Pictures/Fotolocale. */
    fun saveVideoCopyPublic(context: Context, temp: File, sourceName: String): Boolean {
        return try {
            val base = sourceName.substringBeforeLast('.').ifBlank { "VID" }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "${base}_edit_$stamp.mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Fotolocale")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values
            ) ?: return false
            val ok = context.contentResolver.openOutputStream(uri)?.use { out ->
                temp.inputStream().use { it.copyTo(out) }
                true
            } ?: false
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            context.contentResolver.update(uri, values, null, null)
            ok
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Overwrites a public video in place with the rendered file. Must only be
     * called after MediaStore.createWriteRequest was granted. Same truncating
     * file-descriptor write and cache eviction as photo overwrite.
     */
    fun overwriteVideoPublic(context: Context, uri: Uri, temp: File): Boolean {
        val resolver = context.contentResolver
        val ok = try {
            resolver.openFileDescriptor(uri, "rwt")?.use { pfd ->
                FileOutputStream(pfd.fileDescriptor).use { out ->
                    temp.inputStream().use { it.copyTo(out) }
                    out.flush()
                }
                true
            } ?: false
        } catch (e: Exception) {
            try {
                resolver.openOutputStream(uri, "wt")?.use { out ->
                    temp.inputStream().use { it.copyTo(out) }
                    true
                } ?: false
            } catch (e2: Exception) {
                false
            }
        }
        if (ok) evictImageCaches(context, uri)
        return ok
    }

    /** A representative frame for previews, honoring container rotation. */
    fun frameAt(context: Context, uri: Uri, posMs: Long): android.graphics.Bitmap? = try {
        val mmr = MediaMetadataRetriever()
        if (uri.scheme == "content") mmr.setDataSource(context, uri) else mmr.setDataSource(uri.path)
        val bmp = mmr.getFrameAtTime(posMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        mmr.release()
        bmp
    } catch (e: Exception) {
        null
    }
}
