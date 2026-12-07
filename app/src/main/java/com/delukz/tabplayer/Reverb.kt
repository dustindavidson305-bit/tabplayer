package com.delukz.tabplayer

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * v1.4: Fruity McLoops' convolver reverb, ported.
 *
 * In Fruity (app/index.html) the sequencer FX bus is a send/return:
 * each channel feeds a send gain into a ConvolverNode whose buffer is
 * makeImpulse(ctx, 1.9, 2.6) — 1.9 s of white noise shaped by
 * (1 - i/len)^2.6 — and the convolver returns through a 0.9 wet gain
 * into the 0.92 sequencer bus ahead of the master compressor
 * (buildSeqFxBuses). The deck reverb and the DJ reverb send use the
 * same impulse. Fruity never sets convolver.normalize = false, so the
 * Web Audio default (true) applies: the impulse is scaled by the
 * spec's equal-power normalization before convolution.
 *
 * Tab Player is mono, so the impulse is generated as one channel with
 * Fruity's exact formula (a fixed seed instead of Math.random, so the
 * room sounds the same on every play and tests are deterministic),
 * scaled by the Web Audio normalization formula, and convolved with
 * the dry mix in the player: dry + send * convolver(dry) * 0.9, all
 * through the existing 0.92 bus and master compressor, exactly where
 * Fruity puts its return. The send is the Reverb slider (0-90%, the
 * range of Fruity's own reverb mix slider).
 */

/** Fruity's makeImpulse(ctx, dur, decay), one channel, deterministic seed. */
fun fruityImpulse(sampleRate: Int, durSec: Double = 1.9, decay: Double = 2.6, seed: Int = 0x7AB1E): FloatArray {
    val len = (sampleRate * durSec).toInt().coerceAtLeast(1)
    val rnd = Random(seed)
    return FloatArray(len) { i ->
        ((rnd.nextFloat() * 2f - 1f) * (1.0 - i.toDouble() / len).pow(decay)).toFloat()
    }
}

/**
 * The Web Audio ConvolverNode normalization scale (normalize = true,
 * the default Fruity relies on): scaled RMS-power analysis of the
 * impulse, GainCalibration 0.00125 at 44.1 kHz, MinPower floor.
 */
fun convolverNormalizationScale(impulse: FloatArray, sampleRate: Int, channels: Int = 1): Double {
    val gainCalibration = 0.00125
    val gainCalibrationSampleRate = 44100.0
    val minPower = 0.000125
    var channelPower = 0.0
    for (s in impulse) channelPower += s.toDouble() * s
    // power sums every channel; this port holds one channel's samples.
    var power = sqrt(channelPower * channels / (channels * impulse.size.coerceAtLeast(1)))
    if (power.isInfinite() || power.isNaN() || power < minPower) power = minPower
    var scale = 1.0 / power
    scale *= gainCalibration
    if (sampleRate > 0) scale *= gainCalibrationSampleRate / sampleRate
    if (channels == 4) scale *= 0.5 // true-stereo compensation
    return scale
}

/**
 * Streaming linear convolution by uniformly partitioned overlap-add
 * FFT: the impulse is cut into [blockSize] partitions, each block of
 * input is transformed once and multiplied against every partition
 * spectrum (frequency-domain delay line), so a 1.9 s impulse costs
 * about 82 small spectrum multiplies per 1024-sample block instead of
 * a direct 84k-tap multiply per sample. Output for a block is ready
 * in the same block (no added latency beyond the block itself).
 */
class PartitionedConvolver(impulse: FloatArray, val blockSize: Int = 1024) {
    private val fftSize = blockSize * 2
    private val partitions: Int
    private val spectraRe: Array<DoubleArray>
    private val spectraIm: Array<DoubleArray>
    // Ring of past input spectra, newest at [head].
    private val delayRe: Array<DoubleArray>
    private val delayIm: Array<DoubleArray>
    private var head = 0
    private val overlap = DoubleArray(blockSize)
    private val workRe = DoubleArray(fftSize)
    private val workIm = DoubleArray(fftSize)
    private val sumRe = DoubleArray(fftSize)
    private val sumIm = DoubleArray(fftSize)

    init {
        require(blockSize > 0 && (blockSize and (blockSize - 1)) == 0) { "blockSize must be a power of two" }
        partitions = maxOf(1, (impulse.size + blockSize - 1) / blockSize)
        spectraRe = Array(partitions) { DoubleArray(fftSize) }
        spectraIm = Array(partitions) { DoubleArray(fftSize) }
        for (p in 0 until partitions) {
            val re = spectraRe[p]
            val im = spectraIm[p]
            val from = p * blockSize
            val count = minOf(blockSize, impulse.size - from).coerceAtLeast(0)
            for (i in 0 until count) re[i] = impulse[from + i].toDouble()
            fft(re, im, inverse = false)
        }
        delayRe = Array(partitions) { DoubleArray(fftSize) }
        delayIm = Array(partitions) { DoubleArray(fftSize) }
    }

    fun reset() {
        for (a in delayRe) a.fill(0.0)
        for (a in delayIm) a.fill(0.0)
        overlap.fill(0.0)
        head = 0
    }

    /** Convolve one [blockSize] block; returns a fresh output block. */
    fun processBlock(input: FloatArray): FloatArray {
        require(input.size == blockSize) { "expected $blockSize samples, got ${input.size}" }
        workRe.fill(0.0)
        workIm.fill(0.0)
        for (i in 0 until blockSize) workRe[i] = input[i].toDouble()
        fft(workRe, workIm, inverse = false)
        // Push this block's spectrum into the delay line.
        head = (head + 1) % partitions
        workRe.copyInto(delayRe[head])
        workIm.copyInto(delayIm[head])
        // Sum partition p against the input spectrum from p blocks ago.
        sumRe.fill(0.0)
        sumIm.fill(0.0)
        for (p in 0 until partitions) {
            val idx = (head - p + partitions) % partitions
            val xr = delayRe[idx]; val xi = delayIm[idx]
            val hr = spectraRe[p]; val hi = spectraIm[p]
            for (k in 0 until fftSize) {
                sumRe[k] += xr[k] * hr[k] - xi[k] * hi[k]
                sumIm[k] += xr[k] * hi[k] + xi[k] * hr[k]
            }
        }
        fft(sumRe, sumIm, inverse = true)
        val out = FloatArray(blockSize)
        for (i in 0 until blockSize) {
            out[i] = (sumRe[i] + overlap[i]).toFloat()
            overlap[i] = sumRe[blockSize + i]
        }
        return out
    }

    /** Iterative radix-2 FFT in place; inverse includes the 1/n scale. */
    private fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = 2 * PI / len * if (inverse) 1 else -1
            val wr = cos(ang); val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cwr = 1.0; var cwi = 0.0
                val half = len / 2
                for (k in 0 until half) {
                    val ur = re[i + k]; val ui = im[i + k]
                    val vr = re[i + k + half] * cwr - im[i + k + half] * cwi
                    val vi = re[i + k + half] * cwi + im[i + k + half] * cwr
                    re[i + k] = ur + vr; im[i + k] = ui + vi
                    re[i + k + half] = ur - vr; im[i + k + half] = ui - vi
                    val nwr = cwr * wr - cwi * wi
                    cwi = cwr * wi + cwi * wr
                    cwr = nwr
                }
                i += len
            }
            len = len shl 1
        }
        if (inverse) {
            for (i in 0 until n) { re[i] /= n; im[i] /= n }
        }
    }
}

/**
 * The Fruity reverb return as the player uses it: feed it the dry mix
 * block and a send gain (the Reverb slider, 0.0-0.9), get back the wet
 * contribution to add to the dry mix (send * convolver(dry) * 0.9,
 * Fruity's return gain). One instance per playback session.
 */
class FruityReverb(sampleRate: Int = Synth.SAMPLE_RATE, blockSize: Int = 1024) {
    private val convolver: PartitionedConvolver

    /** The normalized impulse actually convolved with (exposed for tests). */
    val impulse: FloatArray

    init {
        val raw = fruityImpulse(sampleRate, IMPULSE_SEC, IMPULSE_DECAY)
        val scale = convolverNormalizationScale(raw, sampleRate)
        impulse = FloatArray(raw.size) { (raw[it] * scale).toFloat() }
        convolver = PartitionedConvolver(impulse, blockSize)
    }

    fun reset() = convolver.reset()

    fun processBlock(dry: FloatArray, sendGain: Float): FloatArray {
        val wet = convolver.processBlock(dry)
        val g = sendGain.coerceIn(0f, MAX_SEND) * RETURN_GAIN
        for (i in wet.indices) wet[i] *= g
        return wet
    }

    companion object {
        const val IMPULSE_SEC = 1.9       // makeImpulse(ctx, 1.9, 2.6)
        const val IMPULSE_DECAY = 2.6
        const val RETURN_GAIN = 0.9f      // revWet.gain.value = 0.9
        const val MAX_SEND = 0.9f         // Fruity's reverb mix slider tops out at 90%
        const val DEFAULT_SEND_PCT = 30   // Tab Player default so the room is audible; slider to 0 for dry
    }
}
