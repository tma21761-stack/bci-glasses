package com.bci.glasses

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * TRCA（任务相关成分分析）的轻量实现：
 * 每个目标用若干段校准数据学习一个空间滤波器，使该目标的多段脑电在投影后尽量“可重复”；
 * 检测时把测试窗口和该目标的平均模板都投影，取两者的 Pearson 相关作为分数。
 *
 * 参考：Nakanishi et al., IEEE TBME 2018（TRCA / ensemble TRCA）。
 */
class SsvepTrcaModel(
    private val windowSamples: Int,
    private val channelCount: Int = 5,
    private val classCount: Int = 4,
) {
    private val filters = Array(classCount) { DoubleArray(channelCount) }
    private val templates = Array(classCount) { DoubleArray(windowSamples) }
    private val fitted = BooleanArray(classCount)

    fun isReady(): Boolean = fitted.all { it }

    /** epochs[c]：第 c 个目标的校准窗口列表，每个窗口为 5 x N。 */
    fun fit(epochs: List<List<Array<DoubleArray>>>): Boolean {
        if (epochs.size != classCount) return false
        for (c in 0 until classCount) {
            val trials = epochs[c].take(60)
            if (trials.size < 2) return false
            val x = trials.map { trial -> Array(channelCount) { ch -> detrend(trial[ch]) } }
            val t = Array(channelCount) { DoubleArray(channelCount) }
            val s = Array(channelCount) { DoubleArray(channelCount) }
            for (i in x.indices) {
                for (a in 0 until channelCount) {
                    for (b in 0 until channelCount) {
                        var sum = 0.0
                        for (k in 0 until windowSamples) sum += x[i][a][k] * x[i][b][k]
                        t[a][b] += sum
                        if (i > 0) {
                            for (j in 0 until i) {
                                var cross = 0.0
                                for (k in 0 until windowSamples) cross += x[i][a][k] * x[j][b][k]
                                s[a][b] += cross
                            }
                        }
                    }
                }
            }
            // 对称化 S：使用 i!=j 的对称和
            for (a in 0 until channelCount) for (b in 0 until channelCount) s[a][b] *= 2.0
            val w = solveLargestGeneralized(s, t) ?: return false
            var norm = 0.0
            for (v in w) norm += v * v
            norm = sqrt(max(norm, 1e-12))
            for (i in w.indices) filters[c][i] = w[i] / norm
            val mean = DoubleArray(windowSamples)
            for (trial in x) {
                for (ch in 0 until channelCount) {
                    val f = filters[c][ch]
                    for (k in 0 until windowSamples) mean[k] += f * trial[ch][k]
                }
            }
            for (k in 0 until windowSamples) mean[k] /= x.size
            for (k in 0 until windowSamples) templates[c][k] = mean[k]
            fitted[c] = true
        }
        return isReady()
    }

    fun score(classIndex: Int, channels: Array<DoubleArray>): Double? {
        if (classIndex !in 0 until classCount || !fitted[classIndex]) return null
        if (channels.size < channelCount) return null
        if (channels.any { it.size < windowSamples }) return null
        val projected = DoubleArray(windowSamples)
        for (ch in 0 until channelCount) {
            val f = filters[classIndex][ch]
            val row = channels[ch]
            for (k in 0 until windowSamples) projected[k] += f * row[k]
        }
        return pearson(projected, templates[classIndex]).coerceIn(-1.0, 1.0).coerceAtLeast(0.0)
    }

    fun saveToFile(path: String) {
        val obj = JSONObject()
        obj.put("windowSamples", windowSamples)
        obj.put("filters", JSONArray().apply {
            for (c in 0 until classCount) {
                put(JSONArray().apply { for (v in filters[c]) put(v) })
            }
        })
        obj.put("templates", JSONArray().apply {
            for (c in 0 until classCount) {
                put(JSONArray().apply { for (v in templates[c]) put(v) })
            }
        })
        obj.put("fitted", JSONArray().apply { for (f in fitted) put(f) })
        java.io.File(path).writeText(obj.toString())
    }

    fun loadFromFile(path: String): Boolean {
        val file = java.io.File(path)
        if (!file.exists()) return false
        return runCatching {
            val obj = JSONObject(file.readText())
            if (obj.getInt("windowSamples") != windowSamples) return false
            val fArr = obj.getJSONArray("filters")
            val tArr = obj.getJSONArray("templates")
            for (c in 0 until classCount) {
                val f = fArr.getJSONArray(c)
                for (i in 0 until channelCount) filters[c][i] = f.getDouble(i)
                val t = tArr.getJSONArray(c)
                for (i in 0 until windowSamples) templates[c][i] = t.getDouble(i)
                fitted[c] = true
            }
            true
        }.getOrDefault(false)
    }

    private fun pearson(a: DoubleArray, b: DoubleArray): Double {
        val n = minOf(a.size, b.size)
        var ma = 0.0
        var mb = 0.0
        for (i in 0 until n) {
            ma += a[i]
            mb += b[i]
        }
        ma /= n
        mb /= n
        var va = 0.0
        var vb = 0.0
        var cov = 0.0
        for (i in 0 until n) {
            val da = a[i] - ma
            val db = b[i] - mb
            va += da * da
            vb += db * db
            cov += da * db
        }
        if (va <= 1e-12 || vb <= 1e-12) return 0.0
        return cov / sqrt(va * vb)
    }

    private fun detrend(source: DoubleArray): DoubleArray {
        val n = source.size
        var sx = 0.0
        var sy = 0.0
        var sxx = 0.0
        var sxy = 0.0
        for (i in 0 until n) {
            val x = i.toDouble()
            sx += x
            sy += source[i]
            sxx += x * x
            sxy += x * source[i]
        }
        val den = n * sxx - sx * sx
        val slope = if (abs(den) > 1e-12) (n * sxy - sx * sy) / den else 0.0
        val intercept = (sy - slope * sx) / n
        return DoubleArray(n) { i -> source[i] - intercept - slope * i }
    }

    /** 解广义特征值问题 S w = λ T w，返回最大特征值对应特征向量。 */
    private fun solveLargestGeneralized(s: Array<DoubleArray>, t: Array<DoubleArray>): DoubleArray? {
        val n = s.size
        val l = cholesky(t) ?: return null
        // U = L^-1 S
        val u = Array(n) { i ->
            DoubleArray(n) { j -> solveLower(l, DoubleArray(n) { k -> s[k][j] })[i] }
        }
        // L^-1 的第 j 列，用于构造 B = L^-1 S L^-T
        val linv = Array(n) { j ->
            solveLower(l, DoubleArray(n) { k -> if (k == j) 1.0 else 0.0 })
        }
        val a = Array(n) { i ->
            DoubleArray(n) { j ->
                var sum = 0.0
                for (k in 0 until n) sum += u[i][k] * linv[j][k]
                sum
            }
        }
        val vector = powerIterationLargest(a) ?: return null
        // w = L^-T vector
        val w = DoubleArray(n)
        for (i in n - 1 downTo 0) {
            var sum = vector[i]
            for (j in i + 1 until n) sum -= l[j][i] * w[j]
            w[i] = sum / l[i][i]
        }
        return w
    }

    private fun powerIterationLargest(a: Array<DoubleArray>): DoubleArray? {
        val n = a.size
        var v = DoubleArray(n) { 1.0 / sqrt(n.toDouble()) }
        repeat(100) {
            val next = DoubleArray(n)
            for (i in 0 until n) {
                var sum = 0.0
                for (j in 0 until n) sum += a[i][j] * v[j]
                next[i] = sum
            }
            val norm = sqrt(next.sumOf { it * it })
            if (norm < 1e-12) return null
            for (i in 0 until n) v[i] = next[i] / norm
        }
        return v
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

    private fun solveLower(l: Array<DoubleArray>, b: DoubleArray): DoubleArray {
        val n = b.size
        val x = DoubleArray(n)
        for (i in 0 until n) {
            var sum = b[i]
            for (k in 0 until i) sum -= l[i][k] * x[k]
            x[i] = sum / l[i][i]
        }
        return x
    }
}
