package com.example.bleaudioviz

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class SpectrumProcessorTest {

    @Test
    fun silenceProducesZeroBands() {
        val processor = SpectrumProcessor()
        val silentFft = ByteArray(1024)
        val bands = processor.computeFromVisualizerFft(silentFft, 44_100_000, 1.0f)

        assertEquals(NUM_BANDS, bands.size)
        assertTrue(bands.all { (it.toInt() and 0xFF) == 0 })
    }

    @Test
    fun highFrequencyToneReachesRightSideAndFullHeightInPcmMode() {
        val processor = SpectrumProcessor()
        val sampleRate = 44_100.0
        val pcm = ShortArray(1024) { i ->
            // 5 kHz sine wave should land in the upper-right bands (around band 12-13)
            (sin(2.0 * PI * 5_000.0 * i / sampleRate) * 18_000.0).toInt().toShort()
        }

        // Feed a few frames so temporal smoothing settles
        var bands = ByteArray(NUM_BANDS)
        repeat(6) {
            bands = processor.computeFromPcm(pcm, pcm.size, sampleRate, 1.0f)
        }

        val values = bands.map { it.toInt() and 0xFF }
        val peakIndex = values.indices.maxBy { values[it] }
        val peakValue = values[peakIndex]

        assertTrue(
            "Expected 5 kHz tone on right side (band >= ${(NUM_BANDS * 0.65).toInt()}), got $peakIndex ($values)",
            peakIndex >= (NUM_BANDS * 0.65).toInt()
        )
        assertTrue("Expected AGC to drive peak near full height (>= 200), got $peakValue ($values)", peakValue >= 200)
    }

    @Test
    fun lowFrequencyToneLandsOnLeftSideInPcmMode() {
        val processor = SpectrumProcessor()
        val sampleRate = 44_100.0
        val pcm = ShortArray(1024) { i ->
            // 100 Hz bass sine wave should land in low bands (left 25%)
            (sin(2.0 * PI * 100.0 * i / sampleRate) * 18_000.0).toInt().toShort()
        }

        var bands = ByteArray(NUM_BANDS)
        repeat(6) {
            bands = processor.computeFromPcm(pcm, pcm.size, sampleRate, 1.0f)
        }

        val values = bands.map { it.toInt() and 0xFF }
        val peakIndex = values.indices.maxBy { values[it] }
        val peakValue = values[peakIndex]

        assertTrue(
            "Expected 100 Hz tone on left side (band <= ${(NUM_BANDS * 0.25).toInt()}), got $peakIndex ($values)",
            peakIndex <= (NUM_BANDS * 0.25).toInt()
        )
        assertTrue("Expected AGC to drive peak near full height (>= 200), got $peakValue ($values)", peakValue >= 200)
    }

    @Test
    fun resampleBandsDownsamples64To24PreservingPeaksAndRange() {
        val source = ByteArray(NUM_BANDS)
        source[0] = 255.toByte()
        source[NUM_BANDS / 2] = 200.toByte()
        source[NUM_BANDS - 1] = 128.toByte()

        val out = FloatArray(24)
        SpectrumProcessor.resampleBands(source, 24, out)

        assertTrue("Expected all resampled values in 0f..1f", out.all { it in 0f..1f })
        assertTrue("Expected left bass peak to remain prominent (>= 0.7), got ${out[0]}", out[0] >= 0.7f)
        assertTrue("Expected mid peak to remain prominent (>= 0.55), got ${out[12]}", out[12] >= 0.55f)
        assertTrue("Expected right treble peak to remain visible (>= 0.35), got ${out[23]}", out[23] >= 0.35f)
        assertEquals(0f, out[5], 0.0001f)
    }

    @Test
    fun resampleBandsIdentityWhenTargetMatchesSourceSize() {
        val source = ByteArray(NUM_BANDS) { i -> ((i * 4) and 0xFF).toByte() }
        val out = FloatArray(NUM_BANDS)

        SpectrumProcessor.resampleBands(source, NUM_BANDS, out)

        for (i in 0 until NUM_BANDS) {
            val expected = (source[i].toInt() and 0xFF) / 255f
            assertEquals(expected, out[i], 0.0001f)
        }
    }

    @Test
    fun resampleBandsHandlesSilence() {
        val source = ByteArray(NUM_BANDS)
        val out = FloatArray(24) { 1f }

        SpectrumProcessor.resampleBands(source, 24, out)

        assertTrue("Expected all zeros for silent input", out.all { it == 0f })
    }

    @Test
    fun musicLikePinkSpectrumBalancesAcrossLeftMidAndRight() {
        val processor = SpectrumProcessor()
        // Simulate typical 8-bit Visualizer FFT of music: strong bass (bins 1..4) rolling off ~1/f^0.85 into treble
        val fft = ByteArray(1024)
        for (b in 1 until 512) {
            val mag = (60.0 / Math.pow(b.toDouble(), 0.85)).coerceIn(0.0, 120.0)
            fft[2 * b] = mag.toInt().toByte()
            fft[2 * b + 1] = 0
        }

        var bands = ByteArray(NUM_BANDS)
        repeat(6) {
            bands = processor.computeFromVisualizerFft(fft, 44_100_000, 1.0f)
        }

        val values = bands.map { it.toInt() and 0xFF }
        val leftAvg = values.take(NUM_BANDS / 3).average()
        val midAvg = values.drop(NUM_BANDS / 3).take(NUM_BANDS / 3).average()
        val rightAvg = values.takeLast(NUM_BANDS / 3).average()

        assertTrue(
            "Expected balanced mids vs bass (midAvg=$midAvg, leftAvg=$leftAvg)",
            midAvg >= leftAvg * 0.65
        )
        assertTrue(
            "Expected active right-side treble vs bass (rightAvg=$rightAvg, leftAvg=$leftAvg)",
            rightAvg >= leftAvg * 0.50
        )
    }
}
