package com.lucrezia.fotolocale

import android.content.ContentValues
import android.content.Context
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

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
    val params: ColorParams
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

private fun sourceFps(format: MediaFormat): Int = try {
    when {
        !format.containsKey(MediaFormat.KEY_FRAME_RATE) -> 30
        else -> try {
            format.getInteger(MediaFormat.KEY_FRAME_RATE)
        } catch (e: Exception) {
            format.getFloat(MediaFormat.KEY_FRAME_RATE).roundToInt()
        }
    }.coerceIn(10, 120)
} catch (e: Exception) {
    30
}

private fun setDataSource(extractor: MediaExtractor, context: Context, uri: Uri) {
    if (uri.scheme == "content") extractor.setDataSource(context, uri, null)
    else extractor.setDataSource(uri.path ?: throw IllegalArgumentException("bad uri"))
}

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
            val fps = sourceFps(vFormat)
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

            // If the audio needs transcoding, do it first entirely into memory
            // (AAC at these bitrates is small); its final format must be known
            // before the muxer starts.
            var audioPassthrough = false
            var audioOutFormat: MediaFormat? = null
            var audioPackets: ArrayList<Triple<ByteArray, Long, Int>>? = null
            if (audioTrack >= 0) {
                val aMimeIn = extractor.getTrackFormat(audioTrack).getString(MediaFormat.KEY_MIME) ?: ""
                if (aMimeIn == MediaFormat.MIMETYPE_AUDIO_AAC) {
                    audioPassthrough = true
                    audioOutFormat = extractor.getTrackFormat(audioTrack)
                } else {
                    val res = transcodeAudioToMemory(context, srcUri, audioTrack, startUs, endUs, cancel)
                    if (res != null) {
                        audioOutFormat = res.first
                        audioPackets = res.second
                    }
                }
            }
            if (cancel.get()) return null

            // Video codecs.
            decoder = MediaCodec.createDecoderByType(vMime)
            decoder.configure(vFormat, null, null, 0)
            decoder.start()

            val bitrate = (outW.toLong() * outH * fps * 0.12).toLong()
                .coerceIn(2_000_000L, 40_000_000L).toInt()
            val encFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(((totalRot % 360) + 360) % 360)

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
            val estFrames = (spanUs * fps / 1_000_000L).coerceAtLeast(1L).toFloat()
            val info = MediaCodec.BufferInfo()
            val tmpRow = ByteArray((maxOf(frameW, outW) * 2) + 8)

            fun startMuxerIfReady() {
                if (!muxerStarted && muxVideoTrack >= 0 &&
                    (audioOutFormat == null || muxAudioTrack >= 0)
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
                        val take = !eos && info.size > 0 && pts >= startUs && pts <= endUs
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
                                                    if (audioPassthrough || audioPackets != null) {
                                                        muxAudioTrack = muxer!!.addTrack(audioOutFormat!!)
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
                                                    onProgress((framesOut / estFrames).coerceIn(0f, 0.98f))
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
                                encoder.queueInputBuffer(encIn, 0, outW * outH * 3 / 2, pts, 0)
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
                                                if (audioPassthrough || audioPackets != null) {
                                                    muxAudioTrack = muxer!!.addTrack(audioOutFormat!!)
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
                                                onProgress((framesOut / estFrames).coerceIn(0f, 0.98f))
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
                            if (audioPassthrough || audioPackets != null) {
                                muxAudioTrack = muxer!!.addTrack(audioOutFormat!!)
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
                            onProgress((framesOut / estFrames).coerceIn(0f, 0.98f))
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
            if (muxerStarted && muxAudioTrack >= 0) {
                if (audioPassthrough) {
                    writeAudioPassthrough(
                        context, srcUri, audioTrack, muxer, muxAudioTrack, startUs, endUs, cancel
                    )
                } else {
                    audioPackets?.forEach { (bytes, pts, flags) ->
                        if (cancel.get()) return null
                        val bi = MediaCodec.BufferInfo()
                        bi.set(0, bytes.size, pts, flags)
                        muxer.writeSampleData(muxAudioTrack, ByteBuffer.wrap(bytes), bi)
                    }
                }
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

    /** Decodes the source audio and re-encodes it as AAC, buffered in memory. */
    private fun transcodeAudioToMemory(
        context: Context,
        srcUri: Uri,
        audioTrack: Int,
        startUs: Long,
        endUs: Long,
        cancel: AtomicBoolean
    ): Pair<MediaFormat, ArrayList<Triple<ByteArray, Long, Int>>>? {
        val ex = MediaExtractor()
        var dec: MediaCodec? = null
        var enc: MediaCodec? = null
        try {
            setDataSource(ex, context, srcUri)
            val inFormat = ex.getTrackFormat(audioTrack)
            val inMime = inFormat.getString(MediaFormat.KEY_MIME) ?: return null
            val sampleRate = inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
            ex.selectTrack(audioTrack)
            ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            dec = MediaCodec.createDecoderByType(inMime)
            dec.configure(inFormat, null, null, 0)
            dec.start()
            val outFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            }
            enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            enc.configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()

            val bytesPerUs = sampleRate.toLong() * channels * 2
            var fedBytes = 0L
            fun fedPts(): Long = fedBytes * 1_000_000L / bytesPerUs

            val packets = ArrayList<Triple<ByteArray, Long, Int>>()
            var finalFormat: MediaFormat? = null
            val dInfo = MediaCodec.BufferInfo()
            val eInfo = MediaCodec.BufferInfo()
            var exDone = false
            var decDone = false
            var encDone = false

            fun drainEnc(wait: Boolean) {
                while (true) {
                    val idx = enc!!.dequeueOutputBuffer(eInfo, if (wait) 10_000L else 0L)
                    when {
                        idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ->
                            finalFormat = enc!!.outputFormat
                        idx >= 0 -> {
                            val eos = (eInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            val cfg = (eInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (eInfo.size > 0 && !cfg) {
                                val b = enc!!.getOutputBuffer(idx)!!
                                val arr = ByteArray(eInfo.size)
                                b.position(eInfo.offset)
                                b.get(arr)
                                packets.add(Triple(arr, eInfo.presentationTimeUs, eInfo.flags))
                            }
                            enc!!.releaseOutputBuffer(idx, false)
                            if (eos) {
                                encDone = true
                                return
                            }
                        }
                        else -> return
                    }
                }
            }

            while (!encDone) {
                if (cancel.get()) return null
                if (!exDone) {
                    val i = dec.dequeueInputBuffer(0)
                    if (i >= 0) {
                        val b = dec.getInputBuffer(i)!!
                        val n = ex.readSampleData(b, 0)
                        if (n < 0 || ex.sampleTime > endUs) {
                            dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            exDone = true
                        } else {
                            dec.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                if (!decDone) {
                    val i = dec.dequeueOutputBuffer(dInfo, 10_000)
                    if (i >= 0) {
                        val eos = (dInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (dInfo.size > 0 && dInfo.presentationTimeUs >= startUs) {
                            val pcm = dec.getOutputBuffer(i)!!
                            pcm.position(dInfo.offset)
                            pcm.limit(dInfo.offset + dInfo.size)
                            while (pcm.hasRemaining()) {
                                var ei = -1
                                while (ei < 0) {
                                    ei = enc.dequeueInputBuffer(10_000)
                                    if (ei < 0) drainEnc(false)
                                    if (cancel.get()) return null
                                }
                                val ib = enc.getInputBuffer(ei)!!
                                ib.clear()
                                val chunk = minOf(pcm.remaining(), ib.capacity())
                                val lim = pcm.limit()
                                pcm.limit(pcm.position() + chunk)
                                ib.put(pcm)
                                pcm.limit(lim)
                                enc.queueInputBuffer(ei, 0, chunk, fedPts(), 0)
                                fedBytes += chunk
                            }
                        }
                        dec.releaseOutputBuffer(i, false)
                        if (eos) {
                            decDone = true
                            var ei = -1
                            while (ei < 0) {
                                ei = enc.dequeueInputBuffer(10_000)
                                if (cancel.get()) return null
                            }
                            enc.queueInputBuffer(ei, 0, 0, fedPts(), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        }
                    }
                }
                drainEnc(decDone)
            }
            val f = finalFormat ?: return null
            return Pair(f, packets)
        } catch (e: Exception) {
            return null
        } finally {
            try { dec?.stop(); dec?.release() } catch (e: Exception) { }
            try { enc?.stop(); enc?.release() } catch (e: Exception) { }
            try { ex.release() } catch (e: Exception) { }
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
