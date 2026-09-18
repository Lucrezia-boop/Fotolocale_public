package com.lucrezia.fotolocale

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Pitch-preserving time stretch (WSOLA: waveform-similarity overlap-add), the
 * same family of algorithm as FFmpeg's atempo and VLC's audio time-stretch.
 *
 * Audio is cut into 40 ms Hann-windowed grains laid down every 20 ms of
 * output. Each grain is read from the input at the nominal position for the
 * requested speed, shifted by up to 12 ms to the spot whose waveform best
 * continues the previous grain, so overlaps add up in phase instead of
 * beating. Speed above 1 shortens, below 1 lengthens; pitch stays put.
 *
 * Streaming: feed interleaved float PCM with [write], collect with [read],
 * finish with [endOfInput]. Memory stays bounded whatever the input length.
 */
class TimeStretcher(private val channels: Int, sampleRate: Int, private val speed: Double) {

    private val n: Int = ((sampleRate * 0.040).toInt() / 2 * 2).coerceAtLeast(64)
    private val hs: Int = n / 2
    private val ha: Double = hs * speed
    private val tol: Int = (sampleRate * 0.012).toInt().coerceAtLeast(8)

    // Periodic Hann: two windows at 50% overlap sum to exactly 1.
    private val window = FloatArray(n) { i -> (0.5 - 0.5 * cos(2.0 * PI * i / n)).toFloat() }

    // Input frames [base, base + len), interleaved.
    private var buf = FloatArray(n * channels * 8)
    private var base = 0L
    private var len = 0
    private var totalIn = 0L
    private var ended = false

    // Second half of the previous grain, waiting for the next one to overlap it.
    private val overlap = FloatArray(hs * channels)
    private var k = 0L
    private var prevPos = -1L

    private var out = FloatArray(hs * channels * 32)
    private var outStart = 0
    private var outEnd = 0

    // Output length control: once input ends, the output is cut to exactly
    // input / speed, so the audio track ends where the retimed video does.
    private var emitted = 0L
    private var target = Long.MAX_VALUE

    // Scratch for the similarity search, reused every grain.
    private var regionMono = FloatArray(0)
    private val targetMono = FloatArray(hs)

    /** Samples (not frames) ready to [read]. */
    val available: Int get() = outEnd - outStart

    /** Appends [count] interleaved samples and processes what is now possible. */
    fun write(samples: FloatArray, count: Int) {
        if (ended || count <= 0) return
        val frames = count / channels
        ensureInCapacity(len + frames)
        System.arraycopy(samples, 0, buf, len * channels, frames * channels)
        len += frames
        totalIn += frames
        process()
    }

    /** Flushes the tail. No more [write] calls after this. */
    fun endOfInput() {
        if (ended) return
        ended = true
        target = (totalIn / speed).roundToLong()
        process()
        val tail = (target - emitted).coerceIn(0L, hs.toLong()).toInt()
        ensureOutCapacity(tail * channels)
        System.arraycopy(overlap, 0, out, outEnd, tail * channels)
        outEnd += tail * channels
        emitted += tail
        overlap.fill(0f)
    }

    /** Copies up to dst.size ready samples into [dst]; returns the count copied. */
    fun read(dst: FloatArray): Int {
        val c = min(dst.size, available)
        System.arraycopy(out, outStart, dst, 0, c)
        outStart += c
        if (outStart == outEnd) {
            outStart = 0
            outEnd = 0
        }
        return c
    }

    // ------------------------------------------------------------------ core

    private fun nominal(step: Long): Long = (step * ha).roundToLong()

    private fun canStep(): Boolean {
        val nom = nominal(k)
        if (ended) return nom < totalIn
        val needGrain = nom + tol + n
        val needTarget = if (prevPos >= 0) prevPos + hs + hs else 0L
        return totalIn >= max(needGrain, needTarget)
    }

    private fun process() {
        while (canStep()) step()
    }

    private fun sample(abs: Long, ch: Int): Float {
        val rel = abs - base
        return if (rel < 0 || rel >= len) 0f else buf[(rel * channels).toInt() + ch]
    }

    private fun mono(abs: Long): Float {
        val rel = abs - base
        if (rel < 0 || rel >= len) return 0f
        val i = (rel * channels).toInt()
        var s = 0f
        for (c in 0 until channels) s += buf[i + c]
        return s
    }

    /**
     * Normalized cross-correlation between the candidate starting at
     * regionMono[off] and the target, sampled every [stride] frames. The
     * search only needs the waveform's shape, so a sparse comb is enough and
     * keeps long slow-downs fast on a phone.
     */
    private fun similarity(off: Int, stride: Int): Float {
        var num = 0f
        var energy = 0f
        var i = 0
        while (i < hs) {
            val a = regionMono[off + i]
            num += a * targetMono[i]
            energy += a * a
            i += stride
        }
        return if (energy > 1e-12f) num / sqrt(energy) else 0f
    }

    private fun step() {
        val nom = nominal(k)
        var best = nom
        if (prevPos >= 0) {
            // The ideal next grain continues the previous one seamlessly.
            val tgt = prevPos + hs
            for (i in 0 until hs) targetMono[i] = mono(tgt + i)
            val lo = max(nom - tol, base)
            val hi = nom + tol
            val span = (hi - lo).toInt() + hs
            if (regionMono.size < span) regionMono = FloatArray(span)
            for (i in 0 until span) regionMono[i] = mono(lo + i)

            // Coarse pass every 4 frames on an 8-frame comb, then refine.
            var bestOff = 0
            var bestScore = Float.NEGATIVE_INFINITY
            val maxOff = (hi - lo).toInt()
            var off = 0
            while (off <= maxOff) {
                val sc = similarity(off, 8)
                if (sc > bestScore) {
                    bestScore = sc
                    bestOff = off
                }
                off += 4
            }
            val center = bestOff
            bestScore = Float.NEGATIVE_INFINITY
            for (d in (center - 3).coerceAtLeast(0)..(center + 3).coerceAtMost(maxOff)) {
                val sc = similarity(d, 2)
                if (sc > bestScore) {
                    bestScore = sc
                    bestOff = d
                }
            }
            best = lo + bestOff
        }

        val emit = if (ended) (target - emitted).coerceIn(0L, hs.toLong()).toInt() else hs
        ensureOutCapacity(emit * channels)
        var o = outEnd
        for (i in 0 until emit) {
            val w = window[i]
            for (ch in 0 until channels) {
                out[o++] = overlap[i * channels + ch] + w * sample(best + i, ch)
            }
        }
        outEnd = o
        emitted += emit
        for (i in 0 until hs) {
            val w = window[hs + i]
            for (ch in 0 until channels) {
                overlap[i * channels + ch] = w * sample(best + hs + i, ch)
            }
        }
        prevPos = best
        k++
        discard()
    }

    /** Drops input no future grain or target can reach. */
    private fun discard() {
        val keepFrom = max(0L, min(prevPos + hs, nominal(k) - tol))
        val drop = (keepFrom - base).toInt().coerceIn(0, len)
        if (drop < n * 2 && len < buf.size / channels) return
        if (drop == 0) return
        System.arraycopy(buf, drop * channels, buf, 0, (len - drop) * channels)
        len -= drop
        base += drop
    }

    private fun ensureInCapacity(frames: Int) {
        val need = frames * channels
        if (need <= buf.size) return
        buf = buf.copyOf(max(need, buf.size * 2))
    }

    private fun ensureOutCapacity(extra: Int) {
        if (outEnd + extra <= out.size) return
        val live = outEnd - outStart
        if (outStart > 0 && live + extra <= out.size) {
            System.arraycopy(out, outStart, out, 0, live)
        } else {
            val bigger = FloatArray(max(out.size * 2, live + extra))
            System.arraycopy(out, outStart, bigger, 0, live)
            out = bigger
        }
        outStart = 0
        outEnd = live
    }
}

/**
 * Chooses which decoded video frames survive a speed change and where they
 * land on the output timeline. Slow-downs keep every frame and stretch the
 * gaps. Speed-ups keep every frame while the output stays at or under
 * [maxFps], and beyond that keep one frame per output slot, so a 16x clip
 * plays at a normal frame rate instead of hundreds of frames per second.
 */
class FrameRetimer(private val speed: Double, srcFps: Double, maxFps: Double = 60.0) {
    val outFps: Double = if (speed <= 1.0) srcFps * speed else min(srcFps * speed, maxFps)
    private val decimate = speed > 1.0 && srcFps * speed > maxFps + 0.5
    private val slotUs = 1_000_000.0 / outFps
    private var nextDue = Double.NEGATIVE_INFINITY

    /** Output pts for a frame at [relPtsUs] after the cut start, or null to drop it. */
    fun map(relPtsUs: Long): Long? {
        val outPts = relPtsUs / speed
        if (!decimate) return outPts.roundToLong()
        // A quarter-slot tolerance absorbs timestamp jitter in phone videos.
        if (outPts + slotUs * 0.25 < nextDue) return null
        nextDue = if (nextDue == Double.NEGATIVE_INFINITY || outPts > nextDue + slotUs) outPts + slotUs
        else nextDue + slotUs
        return outPts.roundToLong()
    }
}
