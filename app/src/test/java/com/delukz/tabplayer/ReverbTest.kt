package com.delukz.tabplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * v1.4 reverb tests: the port of Fruity McLoops' convolver reverb
 * (makeImpulse(ctx, 1.9, 2.6) into a ConvolverNode with the default
 * Web Audio normalization, returned at 0.9). Pins the impulse shape,
 * the normalization scale, exact convolution against a direct
 * reference, a decaying audible tail, and bounded level through the
 * player's master chain at maximum send.
 */
class ReverbTest {

    private fun rms(buf: FloatArray, from: Int, to: Int): Double {
        val a = from.coerceIn(0, buf.size)
        val b = to.coerceIn(a, buf.size)
        if (b <= a) return 0.0
        var s = 0.0
        for (i in a until b) s += buf[i].toDouble() * buf[i]
        return sqrt(s / (b - a))
    }

    @Test
    fun impulseMatchesFruityFormula() {
        val sr = Synth.SAMPLE_RATE
        val imp = fruityImpulse(sr)
        assertEquals((sr * 1.9).toInt(), imp.size)
        // Envelope (1 - i/len)^2.6: early samples can reach near 1,
        // late samples are bounded by the shrunken envelope.
        assertTrue("impulse should start hot", imp.take(sr / 10).maxOf { abs(it) } > 0.5f)
        val lateBound = (1.0 - 0.9).pow(2.6) // envelope at 90% through
        val late = imp.drop((imp.size * 0.9).toInt())
        assertTrue("late impulse exceeds envelope", late.all { abs(it) <= lateBound + 1e-6 })
        // Energy decays across the impulse.
        val first = rms(imp, 0, sr / 2)
        val second = rms(imp, sr / 2, sr)
        val third = rms(imp, sr, imp.size)
        assertTrue("impulse energy should decay: $first $second $third", first > second && second > third)
        // Deterministic: same room every play.
        assertTrue(imp.contentEquals(fruityImpulse(sr)))
    }

    @Test
    fun normalizationScaleMatchesWebAudioSpec() {
        // Constant impulse of 0.5: RMS power = 0.5, scale = 0.00125 / 0.5.
        val flat = FloatArray(44100) { 0.5f }
        assertEquals(0.0025, convolverNormalizationScale(flat, 44100), 1e-9)
        // Sample-rate calibration: half the rate, double the scale.
        assertEquals(0.005, convolverNormalizationScale(flat, 22050), 1e-9)
        // Silence hits the MinPower floor instead of dividing by zero.
        val silent = FloatArray(1024)
        assertEquals(0.00125 / 0.000125, convolverNormalizationScale(silent, 44100), 1e-6)
    }

    @Test
    fun partitionedConvolutionMatchesDirectReference() {
        val rnd = Random(42)
        val block = 64
        val impulse = FloatArray(200) { rnd.nextFloat() * 2f - 1f }
        val input = FloatArray(block * 8) { rnd.nextFloat() * 2f - 1f }
        // Direct convolution reference.
        val expected = DoubleArray(input.size)
        for (n in input.indices) {
            var s = 0.0
            for (k in impulse.indices) {
                if (n - k >= 0) s += input[n - k].toDouble() * impulse[k]
            }
            expected[n] = s
        }
        val conv = PartitionedConvolver(impulse, block)
        val out = FloatArray(input.size)
        for (b in 0 until input.size / block) {
            val chunk = conv.processBlock(input.copyOfRange(b * block, (b + 1) * block))
            chunk.copyInto(out, b * block)
        }
        for (i in out.indices) {
            assertEquals("sample $i", expected[i], out[i].toDouble(), 1e-4)
        }
        // Reset returns to silence.
        conv.reset()
        val silent = conv.processBlock(FloatArray(block))
        assertTrue(silent.all { it == 0f })
    }

    @Test
    fun reverbTailRingsAndDecays() {
        val sr = Synth.SAMPLE_RATE
        val block = 1024
        val reverb = FruityReverb(sr, block)
        // One short dry burst (a picked note), then silence: the wet
        // return should keep ringing after the dry stops, then decay.
        val note = Synth.renderNote(SoundFamily.GUITAR, 0, 52, 110, 0.4)
        val totalBlocks = (sr * 3) / block
        val wet = FloatArray(totalBlocks * block)
        for (b in 0 until totalBlocks) {
            val dry = FloatArray(block)
            for (i in 0 until block) {
                val idx = b * block + i
                if (idx < note.size) dry[i] = note[idx]
            }
            reverb.processBlock(dry, 0.9f).copyInto(wet, b * block)
        }
        assertFalse(wet.any { it.isNaN() })
        val during = rms(wet, 0, sr / 2)
        val tailEarly = rms(wet, (sr * 0.8).toInt(), (sr * 1.2).toInt())
        val tailLate = rms(wet, (sr * 2.2).toInt(), (sr * 2.8).toInt())
        assertTrue("wet should be audible during the note: $during", during > 0.005)
        assertTrue("tail should ring after the note ends: $tailEarly", tailEarly > 0.001)
        assertTrue("tail should decay: early=$tailEarly late=$tailLate", tailLate < tailEarly * 0.5)
    }

    @Test
    fun sendGainScalesWetAndZeroIsSilent() {
        val block = 1024
        val dry = FloatArray(block) { if (it == 0) 1f else 0f }
        val loud = FruityReverb(blockSize = block).processBlock(dry, 0.9f)
        val quiet = FruityReverb(blockSize = block).processBlock(dry, 0.45f)
        val zero = FruityReverb(blockSize = block).processBlock(dry, 0f)
        assertTrue(zero.all { it == 0f })
        for (i in 0 until block) {
            assertEquals(loud[i].toDouble(), quiet[i] * 2.0, 1e-6)
        }
        // Send clamps at Fruity's 90% slider maximum.
        val over = FruityReverb(blockSize = block).processBlock(dry, 5f)
        for (i in 0 until block) assertEquals(loud[i].toDouble(), over[i].toDouble(), 1e-6)
    }

    @Test
    fun maxSendChordStaysUnderCeilingThroughMasterChain() {
        // Densest case: six distorted notes at once, reverb send at the
        // 90% maximum, through the player's real chain (dry + wet into
        // the 0.92 bus, master compressor, soft ceiling).
        val sr = Synth.SAMPLE_RATE
        val block = 1024
        val notes = listOf(40, 45, 50, 55, 59, 64).map {
            Synth.renderNote(SoundFamily.GUITAR, 3, it, 110, 0.7)
        }
        val len = notes.maxOf { it.size } + sr // room for the tail
        val dryMix = FloatArray(len)
        for (nb in notes) for (i in nb.indices) dryMix[i] += nb[i]
        val reverb = FruityReverb(sr, block)
        val comp = MasterCompressor(sr = sr)
        var peak = 0f
        var b = 0
        while (b * block < len) {
            val dry = FloatArray(block)
            for (i in 0 until block) {
                val idx = b * block + i
                if (idx < len) dry[i] = dryMix[idx]
            }
            val wet = reverb.processBlock(dry, FruityReverb.MAX_SEND)
            for (i in 0 until block) {
                val y = softCeiling(comp.process((dry[i] + wet[i]) * 0.92f))
                peak = maxOf(peak, abs(y))
            }
            b++
        }
        assertTrue("max-send chord exceeds ceiling: $peak", peak <= 1.0f)
        assertTrue("max-send chord suspiciously quiet: $peak", peak > 0.2f)
    }
}
