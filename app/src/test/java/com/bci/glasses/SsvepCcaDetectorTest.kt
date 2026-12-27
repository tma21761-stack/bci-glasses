package com.bci.glasses

import java.util.Random
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SsvepCcaDetectorTest {

    private val sampleRate = 1000
    private val windowSamples = 1500
    private val detector = SsvepCcaDetector(sampleRate, windowSamples, 3)

    private fun ssvepSignal(
        frequency: Double,
        amplitude: Double,
        noise: Double,
        seed: Long = 7L,
    ): Array<DoubleArray> {
        val random = Random(seed)
        return Array(5) { channel ->
            DoubleArray(windowSamples) { index ->
                val t = index.toDouble() / sampleRate
                val phase = 2.0 * PI * frequency * t
                amplitude * sin(phase) * (1.0 - 0.08 * channel) +
                    amplitude * 0.3 * sin(2.0 * phase) +
                    random.nextGaussian() * noise
            }
        }
    }

    private fun noiseOnly(noise: Double, seed: Long): Array<DoubleArray> {
        val random = Random(seed)
        return Array(5) { DoubleArray(windowSamples) { random.nextGaussian() * noise } }
    }

    @Test
    fun strongTenHertzResponseScoresHigh() {
        val score = detector.score(10.0, ssvepSignal(10.0, amplitude = 6.0, noise = 3.0))
        assertNotNull(score)
        assertTrue("10 Hz 合成响应应得高分，实际 rho=$score", score!! > 0.7)
    }

    @Test
    fun noiseOnlyScoresLow() {
        val score = detector.score(10.0, noiseOnly(noise = 3.0, seed = 11L))
        assertNotNull(score)
        assertTrue("纯噪声应得低分，实际 rho=$score", score!! < 0.4)
    }

    @Test
    fun frequencyIsDiscriminative() {
        val channels = ssvepSignal(12.0, amplitude = 6.0, noise = 3.0)
        val at12 = detector.score(12.0, channels)
        val at10 = detector.score(10.0, channels)
        assertNotNull(at12)
        assertNotNull(at10)
        assertTrue("12 Hz 信号对 12 Hz 模板应明显高于 10 Hz，实际 $at12 vs $at10", at12!! > at10!! + 0.1)
    }

    @Test
    fun scoreIsInUnitRange() {
        val score = detector.score(10.0, ssvepSignal(10.0, amplitude = 20.0, noise = 1.0))
        assertNotNull(score)
        assertTrue("rho 必须在 [0,1]，实际 $score", score!! in 0.0..1.0)
    }
}
