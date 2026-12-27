package com.bci.glasses

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** App 可切换的 SSVEP 检测算法。 */
enum class SsvepAlgorithm(val label: String) {
    CCA("CCA"),
    FBCCA("FBCCA"),
    MSI("MSI"),
    TRCA("TRCA");

    fun next(): SsvepAlgorithm = entries[(ordinal + 1) % entries.size]
}

/**
 * 单/多目标 SSVEP 检测器，支持三种算法：
 * - CCA   ：经典典型相关分析（基频+谐波参考）
 * - FBCCA ：滤波器组 CCA（Chen et al., 2015），多子带加权，短窗更稳
 * - MSI   ：最小能量组合（Friman et al., 2007 的简化实现），用空间滤波后的信噪比评分
 *
 * 三个算法都返回 0~1 的分数，数值越大表示该频率的响应越强；
 * 具体阈值需要按算法分别调整（数值尺度略有差异）。
 */
class SsvepCcaDetector(
    private val sampleRateHz: Int,
    val windowSamples: Int,
    private val harmonics: Int = 3,
) {
    init {
        require(sampleRateHz > 0) { "采样率必须为正" }
        require(windowSamples >= sampleRateHz / 2) { "检测窗口至少 0.5 秒" }
        require(harmonics in 1..5) { "谐波阶数必须在 1..5" }
    }

    private val referenceRows = 2 * harmonics
    private val timeAxis = DoubleArray(windowSamples) { it.toDouble() / sampleRateHz }

    // FBCCA 子带：只用 3 个较低子带，避免高频子带把目标差异稀释
    private val fbccaBands = listOf(
        6.0 to 45.0,
        14.0 to 45.0,
        22.0 to 45.0,
    )
    private val fbccaFilters = fbccaBands.map { (lo, hi) -> BiquadBandpass(sampleRateHz.toDouble(), lo, hi) }

    fun score(frequencyHz: Double, channels: Array<DoubleArray>): Double? {
        val ref = referenceFor(frequencyHz) ?: return null
        val x = prepare(channels) ?: return null
        return ccaRho(x, ref)
    }

    fun scoreFbcca(frequencyHz: Double, channels: Array<DoubleArray>): Double? {
        val ref = referenceFor(frequencyHz) ?: return null
        if (channels.size < CHANNEL_COUNT) return null
        // 每个子带单独做 CCA，取最强子带的 rho（不再 5 带平均，避免目标差异被抹平）
        var best = 0.0
        for (band in fbccaFilters.indices) {
            val filtered = Array(CHANNEL_COUNT) { ch ->
                detrend(fbccaFilters[band].apply(channels[ch]))
            }
            val rho = ccaRho(filtered, ref) ?: continue
            if (rho > best) best = rho
        }
        return best.coerceIn(0.0, 1.0)
    }

    fun scoreMsi(frequencyHz: Double, channels: Array<DoubleArray>): Double? {
        val ref = referenceFor(frequencyHz) ?: return null
        if (channels.size < CHANNEL_COUNT) return null
        val n = windowSamples
        val x = Array(CHANNEL_COUNT) { ch -> detrend(channels[ch]) }
        val cxx = covariance(x, x)
        val cxy = covariance(x, ref)
        val cyy = covariance(ref, ref)
        // Cs = Cxy Cyy^-1 Cxy^T（参考信号近似正交，用对角逆即可）
        val yInv = DoubleArray(referenceRows) { r ->
            if (cyy[r][r] > 1e-12) 1.0 / cyy[r][r] else 0.0
        }
        val cs = Array(CHANNEL_COUNT) { i ->
            DoubleArray(CHANNEL_COUNT) { j ->
                var sum = 0.0
                for (r in 0 until referenceRows) {
                    sum += cxy[i][r] * yInv[r] * cxy[j][r]
                }
                sum
            }
        }
        val cn = Array(CHANNEL_COUNT) { i ->
            DoubleArray(CHANNEL_COUNT) { j -> cxx[i][j] - cs[i][j] }
        }
        // 正则化：噪声协方差必须有正定性
        var traceCn = 0.0
        for (i in 0 until CHANNEL_COUNT) traceCn += cn[i][i]
        val reg = max(traceCn * 1e-3, 1e-9)
        for (i in 0 until CHANNEL_COUNT) cn[i][i] += reg
        val l = cholesky(cn) ?: return null
        // U = L^-1 Cs
        val u = Array(CHANNEL_COUNT) { i ->
            DoubleArray(CHANNEL_COUNT) { j ->
                forwardSolve(l, DoubleArray(CHANNEL_COUNT) { k -> cs[k][j] })[i]
            }
        }
        // Linv 的第 j 列（解 L x = e_j），B = L^-1 Cs L^-T
        val linv = Array(CHANNEL_COUNT) { j ->
            forwardSolve(l, DoubleArray(CHANNEL_COUNT) { k -> if (k == j) 1.0 else 0.0 })
        }
        val b = Array(CHANNEL_COUNT) { i ->
            DoubleArray(CHANNEL_COUNT) { j ->
                var sum = 0.0
                for (k in 0 until CHANNEL_COUNT) sum += u[i][k] * linv[j][k]
                sum
            }
        }
        val lambda = largestEigenvalue(b).coerceAtLeast(0.0)
        // 信噪比映射到 0~1
        return (lambda / (1.0 + lambda)).coerceIn(0.0, 1.0)
    }

    private fun prepare(channels: Array<DoubleArray>): Array<DoubleArray>? {
        if (channels.size < CHANNEL_COUNT) return null
        if (channels.any { it.size < windowSamples }) return null
        return Array(CHANNEL_COUNT) { index -> detrend(channels[index]) }
    }

    private fun referenceFor(frequencyHz: Double): Array<DoubleArray>? {
        if (frequencyHz <= 0.0) return null
        val ref = Array(referenceRows) { DoubleArray(windowSamples) }
        for (h in 1..harmonics) {
            val s = ref[2 * (h - 1)]
            val c = ref[2 * (h - 1) + 1]
            var sumS = 0.0
            var sumC = 0.0
            for (i in 0 until windowSamples) {
                val phase = 2.0 * PI * h * frequencyHz * timeAxis[i]
                s[i] = sin(phase)
                c[i] = cos(phase)
                sumS += s[i]
                sumC += c[i]
            }
            sumS /= windowSamples
            sumC /= windowSamples
            for (i in 0 until windowSamples) {
                s[i] -= sumS
                c[i] -= sumC
            }
        }
        return ref
    }

    private fun ccaRho(x: Array<DoubleArray>, ref: Array<DoubleArray>): Double? {
        val cxx = covariance(x, x)
        val cxy = covariance(x, ref)
        val cyy = covariance(ref, ref)
        val trace = (0 until CHANNEL_COUNT).sumOf { cxx[it][it] } / CHANNEL_COUNT
        val xReg = max(trace * 1e-4, 1e-9)
        for (i in 0 until CHANNEL_COUNT) cxx[i][i] += xReg
        for (i in 0 until referenceRows) cyy[i][i] += 1e-6

        val lx = cholesky(cxx) ?: return null
        val ly = cholesky(cyy) ?: return null
        val z = Array(CHANNEL_COUNT) { DoubleArray(referenceRows) }
        for (col in 0 until referenceRows) {
            val b = DoubleArray(CHANNEL_COUNT) { row -> cxy[row][col] }
            val solved = forwardSolve(lx, b)
            for (row in 0 until CHANNEL_COUNT) z[row][col] = solved[row]
        }
        val k = Array(CHANNEL_COUNT) { row -> forwardSolve(ly, z[row]) }
        val b = Array(CHANNEL_COUNT) { i ->
            DoubleArray(CHANNEL_COUNT) { j ->
                var sum = 0.0
                for (c in 0 until referenceRows) sum += k[i][c] * k[j][c]
                sum
            }
        }
        val lambda = largestEigenvalue(b)
        return sqrt(max(lambda, 0.0)).coerceIn(0.0, 1.0)
    }

    private fun detrend(source: DoubleArray): DoubleArray {
        val n = windowSamples
        var sx = 0.0
        var sy = 0.0
        var sxx = 0.0
        var sxy = 0.0
        for (i in 0 until n) {
            val x = i.toDouble()
            val y = source[i]
            sx += x
            sy += y
            sxx += x * x
            sxy += x * y
        }
        val denominator = n * sxx - sx * sx
        val slope = if (abs(denominator) > 1e-12) (n * sxy - sx * sy) / denominator else 0.0
        val intercept = (sy - slope * sx) / n
        return DoubleArray(n) { i -> source[i] - intercept - slope * i }
    }

    private fun covariance(a: Array<DoubleArray>, b: Array<DoubleArray>): Array<DoubleArray> {
        val rows = a.size
        val cols = b.size
        val n = windowSamples
        return Array(rows) { i ->
            DoubleArray(cols) { j ->
                var sum = 0.0
                val ai = a[i]
                val bj = b[j]
                for (k in 0 until n) sum += ai[k] * bj[k]
                sum / n
            }
        }
    }

    private fun cholesky(matrix: Array<DoubleArray>): Array<DoubleArray>? {
        val n = matrix.size
        val l = Array(n) { DoubleArray(n) }
        for (i in 0 until n) {
            for (j in 0..i) {
                var sum = matrix[i][j]
                for (k in 0 until j) sum -= l[i][k] * l[j][k]
                if (i == j) {
                    if (sum <= 1e-12) return null
                    l[i][j] = sqrt(sum)
                } else {
                    l[i][j] = sum / l[j][j]
                }
            }
        }
        return l
    }

    private fun forwardSolve(l: Array<DoubleArray>, b: DoubleArray): DoubleArray {
        val n = b.size
        val x = DoubleArray(n)
        for (i in 0 until n) {
            var sum = b[i]
            for (k in 0 until i) sum -= l[i][k] * x[k]
            x[i] = sum / l[i][i]
        }
        return x
    }

    private fun largestEigenvalue(b: Array<DoubleArray>): Double {
        val n = b.size
        val vector = DoubleArray(n) { 1.0 / sqrt(n.toDouble()) }
        repeat(64) {
            val next = DoubleArray(n)
            for (i in 0 until n) {
                var sum = 0.0
                for (j in 0 until n) sum += b[i][j] * vector[j]
                next[i] = sum
            }
            val norm = sqrt(next.sumOf { it * it })
            if (norm < 1e-15) return 0.0
            for (i in 0 until n) vector[i] = next[i] / norm
        }
        var lambda = 0.0
        for (i in 0 until n) {
            var sum = 0.0
            for (j in 0 until n) sum += b[i][j] * vector[j]
            lambda += vector[i] * sum
        }
        return lambda
    }

    /** 对称矩阵最小特征值（Jacobi 旋转）。 */
    private fun smallestEigenvalueSymmetric(source: Array<DoubleArray>): Double {
        val n = source.size
        val a = Array(n) { source[it].copyOf() }
        repeat(30) {
            var maxOff = 0.0
            var p = 0
            var q = 1
            for (i in 0 until n) {
                for (j in i + 1 until n) {
                    if (abs(a[i][j]) > maxOff) {
                        maxOff = abs(a[i][j])
                        p = i
                        q = j
                    }
                }
            }
            if (maxOff < 1e-10) {
                return (0 until n).minOf { a[it][it] }
            }
            val theta = 0.5 * atan2(2.0 * a[p][q], a[q][q] - a[p][p])
            val c = cos(theta)
            val s = sin(theta)
            val app = a[p][p]
            val aqq = a[q][q]
            val apq = a[p][q]
            a[p][p] = c * c * app - 2.0 * s * c * apq + s * s * aqq
            a[q][q] = s * s * app + 2.0 * s * c * apq + c * c * aqq
            a[p][q] = 0.0
            a[q][p] = 0.0
            for (r in 0 until n) {
                if (r == p || r == q) continue
                val arp = a[r][p]
                val arq = a[r][q]
                a[r][p] = c * arp - s * arq
                a[p][r] = a[r][p]
                a[r][q] = s * arp + c * arq
                a[q][r] = a[r][q]
            }
        }
        return (0 until n).minOf { a[it][it] }
    }

    private companion object {
        const val CHANNEL_COUNT = 5
    }
}

/** 2 阶带通滤波器（RBJ 公式，直接 II 型），用于 FBCCA 的子带滤波。 */
private class BiquadBandpass(sampleRate: Double, lowHz: Double, highHz: Double) {
    private val b0: Double
    private val b1: Double
    private val b2: Double
    private val a1: Double
    private val a2: Double

    init {
        val f0 = (lowHz + highHz) / 2.0
        val band = (highHz - lowHz).coerceAtLeast(1.0)
        val w0 = 2.0 * PI * f0 / sampleRate
        val alpha = sin(w0) / (2.0 * (f0 / band))
        val a0 = 1.0 + alpha
        b0 = alpha / a0
        b1 = 0.0
        b2 = -alpha / a0
        a1 = -2.0 * cos(w0) / a0
        a2 = (1.0 - alpha) / a0
    }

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
}
