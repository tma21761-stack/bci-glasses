package com.bci.glasses

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.cos
import kotlin.math.PI
import kotlin.math.sqrt

/**
 * 5 通道窗口预处理：
 *   notch 50 Hz → bandpass 6–45 Hz → artifact check
 *
 * 滤波器为 RBJ 二阶节；窗口较短时用零初值，会有轻微起始瞬态。
 * 伪迹判定：任一通道去均值后的峰峰值 > ARTIFACT_P2P_UV。
 */
class SignalPreprocessor(sampleRateHz: Int) {
    private val notch = Biquad.notch(sampleRateHz.toDouble(), 50.0, 25.0)
    private val band = Biquad.bandpass(sampleRateHz.toDouble(), 6.0, 45.0)

    fun process(channels: Array<DoubleArray>): Array<DoubleArray> =
        Array(channels.size) { ch -> band.apply(notch.apply(channels[ch])) }

    /** 返回各通道峰峰值中的最大值（µV）。 */
    fun maxPeakToPeak(channels: Array<DoubleArray>): Double {
        var worst = 0.0
        for (ch in channels) {
            if (ch.isEmpty()) continue
            var mean = 0.0
            for (v in ch) mean += v
            mean /= ch.size
            var lo = Double.MAX_VALUE
            var hi = -Double.MAX_VALUE
            for (v in ch) {
                val x = v - mean
                if (x < lo) lo = x
                if (x > hi) hi = x
            }
            worst = max(worst, hi - lo)
        }
        return worst
    }

    fun isArtifact(channels: Array<DoubleArray>): Boolean =
        maxPeakToPeak(channels) > ARTIFACT_P2P_UV

    companion object {
        const val ARTIFACT_P2P_UV = 250.0
    }
}

/** 简单 RBJ biquad 滤波器。 */
private class Biquad private constructor(
    private val b0: Double,
    private val b1: Double,
    private val b2: Double,
    private val a1: Double,
    private val a2: Double,
) {
    fun apply(input: DoubleArray): DoubleArray {
        val out = DoubleArray(input.size)
        var x1 = 0.0
        var x2 = 0.0
        var y1 = 0.0
        var y2 = 0.0
        for (i in input.indices) {
            val x0 = input[i]
            val y0 = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            out[i] = y0
            x2 = x1
            x1 = x0
            y2 = y1
            y1 = y0
        }
        return out
    }

    companion object {
        fun notch(fs: Double, freq: Double, q: Double): Biquad {
            val w0 = 2.0 * PI * freq / fs
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            return Biquad(
                b0 = 1.0 / a0,
                b1 = -2.0 * cos(w0) / a0,
                b2 = 1.0 / a0,
                a1 = -2.0 * cos(w0) / a0,
                a2 = (1.0 - alpha) / a0,
            )
        }

        fun bandpass(fs: Double, low: Double, high: Double): Biquad {
            val f0 = (low + high) / 2.0
            val bw = (high - low).coerceAtLeast(1.0)
            val w0 = 2.0 * PI * f0 / fs
            val alpha = sin(w0) / (2.0 * (f0 / bw))
            val a0 = 1.0 + alpha
            return Biquad(
                b0 = alpha / a0,
                b1 = 0.0,
                b2 = -alpha / a0,
                a1 = -2.0 * cos(w0) / a0,
                a2 = (1.0 - alpha) / a0,
            )
        }
    }
}
