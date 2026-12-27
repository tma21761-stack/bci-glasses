package com.bci.glasses

import android.app.Activity
import android.app.AlertDialog
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * 单目标 SSVEP 触发模式（原型）。
 *
 * 流程：
 * 1. 屏幕上只有一个 10 Hz 闪烁块，同时从 Recorder 接收 1000 Hz / 8 EEG + 1 event 数据；
 * 2. 每 100 ms 取最近 1.5 s 的 5 个枕区通道，做 10 Hz CCA 打分；
 * 3. 平滑评分连续 5 窗（约 0.5 s）超过阈值 → 触发一次（不应期 2 s）；
 * 4. 触发动作：屏幕绿色边框 + 大字提示，写入 JSONL 事件日志；
 * 5. 支持「校准」：6 s 不看屏幕（基线）+ 6 s 盯住闪块，自动计算检测阈值。
 *
 * 注意：这是检测/触发闭环的最小原型，不含分类器以外的控制协议；
 * 外部指令（UDP/串口等）可以在 trigger() 处接入。
 */
class SsvepSwitchActivity : Activity() {

    private lateinit var view: SsvepSwitchView
    private lateinit var settings: DeviceSettings
    private lateinit var liveSource: NeuracleTcpEegSource
    private lateinit var detector: SsvepCcaDetector
    private val handler = Handler(Looper.getMainLooper())
    private val occipitalSlots = PersonalCaptureSpec.OCCIPITAL_MODEL_SLOTS

    private var threshold = DEFAULT_THRESHOLD
    private var ema = 0.0
    private var hasEma = false
    private var consecutive = 0
    private var triggerCount = 0
    private var lastTriggerAtMs = 0L
    private var armed = true
    private var running = false
    private var lastStatusLogMs = 0L

    private var calibrating = false
    private var calibrationPhase = 0 // 0=未校准, 1=基线采集, 2=目标采集
    private var calibrationPhaseStartMs = 0L
    private var baseline95 = 0.0
    private val phaseScores = ArrayList<Double>()

    private lateinit var logFile: File

    private val evaluateRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            runCatching { evaluate() }
            if (running) handler.postDelayed(this, EVAL_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enterImmersiveMode()

        settings = DeviceSettings.load(this)
        threshold = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
            .getFloat(KEY_THRESHOLD, DEFAULT_THRESHOLD.toFloat()).toDouble()
        liveSource = createSource(settings.profile)
        detector = SsvepCcaDetector(SAMPLE_RATE_HZ, WINDOW_SAMPLES, HARMONICS)

        view = SsvepSwitchView(this).apply {
            frequencyHz = TARGET_HZ
            setRefreshRate(displayRefreshRate())
        }

        val root = FrameLayout(this)
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
        root.addView(buildButtonBar(), FrameLayout.LayoutParams(-1, dp(58), Gravity.BOTTOM))
        setContentView(root)

        setupLogger()
        view.update("连接中…", null, null, threshold, 0, REQUIRED_CONSECUTIVE, 0)
        handler.post(evaluateRunnable)
    }

    override fun onResume() {
        super.onResume()
        if (!running) {
            running = true
            handler.removeCallbacks(evaluateRunnable)
            handler.post(evaluateRunnable)
        }
    }

    override fun onPause() {
        running = false
        handler.removeCallbacks(evaluateRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        logEvent("SESSION_END", JSONObject().put("trigger_count", triggerCount))
        runCatching { liveSource.close() }
        super.onDestroy()
    }

    private fun buildButtonBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), dp(8))
        }
        bar.addView(Button(this).apply {
            text = "校准（自动定阈值）"
            isAllCaps = false
            setOnClickListener { startCalibration() }
        }, LinearLayout.LayoutParams(0, dp(48), 1.6f))
        bar.addView(Button(this).apply {
            text = "重置计数"
            isAllCaps = false
            setOnClickListener {
                triggerCount = 0
                logEvent("RESET_COUNT")
                view.update("连接状态见上", null, null, threshold, 0, REQUIRED_CONSECUTIVE, 0)
            }
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        return bar
    }

    private fun evaluate() {
        val status = liveSource.statusSnapshot(WINDOW_SECONDS)
        val statusText = status.sourceStatus
        if (!status.dataAvailable) {
            consecutive = 0
            hasEma = false
            ema = 0.0
            view.update(statusText, null, null, threshold, 0, REQUIRED_CONSECUTIVE, triggerCount)
            logStatus(statusText, null, null)
            return
        }
        val window = liveSource.nextWindow(WINDOW_SECONDS)
        if (!window.dataAvailable) {
            consecutive = 0
            view.update(statusText, null, null, threshold, 0, REQUIRED_CONSECUTIVE, triggerCount)
            logStatus(statusText, null, null)
            return
        }
        val samples = detector.windowSamples
        val channels = Array(occipitalSlots.size) { index ->
            val channel = window.channels.getOrNull(occipitalSlots[index])
            if (channel == null || channel.size < samples) {
                DoubleArray(samples)
            } else {
                channel.copyOfRange(channel.size - samples, channel.size)
            }
        }
        val score = detector.score(TARGET_HZ, channels)
        if (score == null) {
            consecutive = 0
            view.update(statusText, null, null, threshold, 0, REQUIRED_CONSECUTIVE, triggerCount)
            logStatus(statusText, null, null)
            return
        }
        ema = if (!hasEma) score else ema * 0.6 + score * 0.4
        hasEma = true

        // 校准阶段：只采集评分，不触发
        if (calibrating) {
            val elapsed = SystemClock.elapsedRealtime() - calibrationPhaseStartMs
            if (elapsed <= CALIBRATION_MILLIS) {
                phaseScores.add(score)
                view.update(
                    statusText, score, ema, threshold, 0, REQUIRED_CONSECUTIVE, triggerCount,
                )
                return
            }
            advanceCalibrationPhase()
            return
        }

        // 触发判定：连续 N 窗超阈值 + 不应期；触发一次后需等评分回落（移开视线）才重新武装
        if (!armed && ema < threshold * REARM_RATIO) {
            armed = true
            logEvent("REARM", JSONObject().put("ema", round3(ema)))
        }
        if (ema >= threshold) {
            consecutive = (consecutive + 1).coerceAtMost(REQUIRED_CONSECUTIVE)
        } else {
            consecutive = 0
        }
        val now = SystemClock.elapsedRealtime()
        if (armed && consecutive >= REQUIRED_CONSECUTIVE && now - lastTriggerAtMs >= REFRACTORY_MS) {
            lastTriggerAtMs = now
            consecutive = 0
            armed = false
            triggerCount++
            onTrigger(score)
        }
        view.update(statusText, score, ema, threshold, consecutive, REQUIRED_CONSECUTIVE, triggerCount)
        logStatus(statusText, score, ema)
    }

    /** 触发动作入口：当前是屏幕提示 + JSONL 记录，外部命令可在此接入。 */
    private fun onTrigger(score: Double) {
        view.flashTrigger(triggerCount)
        logEvent(
            "TRIGGER",
            JSONObject()
                .put("index", triggerCount)
                .put("score", round3(score))
                .put("ema", round3(ema))
                .put("threshold", round3(threshold)),
        )
    }

    private fun startCalibration() {
        if (calibrating) return
        calibrating = true
        calibrationPhase = 1
        phaseScores.clear()
        calibrationPhaseStartMs = SystemClock.elapsedRealtime()
        view.setFlickerEnabled(false)
        view.setCalibrationText("校准 1/2：请放松、不要盯屏幕（6 秒）")
        logEvent("CALIBRATION_BASELINE_START")
    }

    private fun advanceCalibrationPhase() {
        when (calibrationPhase) {
            1 -> {
                baseline95 = percentile(phaseScores, 95.0)
                logEvent("CALIBRATION_BASELINE_DONE", JSONObject().put("baseline_p95", round3(baseline95)))
                calibrationPhase = 2
                phaseScores.clear()
                calibrationPhaseStartMs = SystemClock.elapsedRealtime()
                view.setFlickerEnabled(true)
                view.setCalibrationText("校准 2/2：请盯住闪块（6 秒）")
                logEvent("CALIBRATION_TARGET_START")
            }
            2 -> {
                val targetMedian = percentile(phaseScores, 50.0)
                var newThreshold = baseline95 + 0.35 * (targetMedian - baseline95)
                if (targetMedian - baseline95 < 0.05) {
                    // 目标段没有明显高于基线：退回到保守阈值，并提示用户
                    newThreshold = maxOf(baseline95 + 0.05, 0.35)
                }
                threshold = newThreshold.coerceIn(0.10, 0.95)
                getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit()
                    .putFloat(KEY_THRESHOLD, threshold.toFloat()).apply()
                calibrating = false
                calibrationPhase = 0
                phaseScores.clear()
                view.setCalibrationText(null)
                view.setFlickerEnabled(true)
                logEvent(
                    "CALIBRATION_DONE",
                    JSONObject()
                        .put("baseline_p95", round3(baseline95))
                        .put("target_median", round3(targetMedian))
                        .put("threshold", round3(threshold)),
                )
                AlertDialog.Builder(this)
                    .setTitle("校准结果")
                    .setMessage(
                        "基线 95% 分位：${fmt(baseline95)}\n" +
                            "注视目标中位数：${fmt(targetMedian)}\n" +
                            "检测阈值：${fmt(threshold)}" +
                            if (targetMedian - baseline95 < 0.05) "\n\n⚠ 目标段没有明显高于基线，检查电极/注视是否到位。" else "",
                    )
                    .setPositiveButton("开始检测", null)
                    .show()
            }
        }
    }

    private fun logStatus(statusText: String, score: Double?, emaValue: Double?) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastStatusLogMs < 1000L) return
        lastStatusLogMs = now
        val extra = JSONObject()
            .put("source", statusText)
            .put("threshold", round3(threshold))
            .put("consecutive", consecutive)
            .put("trigger_count", triggerCount)
        if (score != null) extra.put("score", round3(score))
        if (emaValue != null) extra.put("ema", round3(emaValue))
        logEvent("STATUS", extra)
    }

    private fun setupLogger() {
        val dir = File(filesDir, "ssvep_switch").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        logFile = File(dir, "switch_$stamp.jsonl")
        logEvent(
            "SESSION_START",
            JSONObject()
                .put("frequency_hz", TARGET_HZ)
                .put("profile", settings.profile.displayName)
                .put("threshold", round3(threshold))
                .put("window_seconds", WINDOW_SECONDS)
                .put("harmonics", HARMONICS)
                .put("required_consecutive", REQUIRED_CONSECUTIVE)
                .put("refractory_ms", REFRACTORY_MS)
                .put("refresh_rate_hz", displayRefreshRate()),
        )
    }

    private fun logEvent(type: String, extra: JSONObject? = null) {
        val json = JSONObject()
            .put("type", type)
            .put("wall_time_ms", System.currentTimeMillis())
            .put("uptime_ms", SystemClock.elapsedRealtime())
        if (extra != null) {
            for (key in extra.keys()) json.put(key, extra.get(key))
        }
        runCatching {
            synchronized(logFile) { logFile.appendText(json.toString() + "\n") }
        }
    }

    private fun createSource(profile: DeviceProfile): NeuracleTcpEegSource =
        NeuracleTcpEegSource(
            hosts = profile.amplifier.hosts,
            port = profile.amplifier.port,
            nChannels = profile.amplifier.channelCount,
            eegChannelCount = profile.amplifier.eegChannelCount,
            eventChannelCount = profile.amplifier.eventChannelCount,
            packetSamples = profile.amplifier.packetSamples,
            rawSampleRateHz = profile.amplifier.rawSampleRateHz,
            deviceTo32Map = profile.amplifier.channelMap,
            streamFormat = profile.amplifier.streamFormat,
        )

    private fun enterImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.decorView.post {
                window.decorView.windowInsetsController?.apply {
                    hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
    }

    @Suppress("DEPRECATION")
    private fun displayRefreshRate(): Double = windowManager.defaultDisplay.refreshRate.toDouble()

    private fun percentile(values: List<Double>, p: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val rank = (p / 100.0) * (sorted.size - 1)
        val low = floor(rank).toInt()
        val high = ceil(rank).toInt()
        return if (low == high) {
            sorted[low]
        } else {
            sorted[low] + (rank - low) * (sorted[high] - sorted[low])
        }
    }

    private fun round3(value: Double): Double = (value * 1000.0).roundToInt() / 1000.0

    private fun fmt(value: Double): String = String.format(Locale.US, "%.2f", value)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val TARGET_HZ = 10.0
        const val SAMPLE_RATE_HZ = 1000
        const val WINDOW_SECONDS = 1.5
        const val WINDOW_SAMPLES = (SAMPLE_RATE_HZ * WINDOW_SECONDS).toInt()
        const val HARMONICS = 3
        const val EVAL_INTERVAL_MS = 100L
        const val REQUIRED_CONSECUTIVE = 5
        const val REFRACTORY_MS = 2_000L
        const val REARM_RATIO = 0.7
        const val CALIBRATION_MILLIS = 6_000L
        const val DEFAULT_THRESHOLD = 0.40
        const val PREFERENCES = "ssvep_switch"
        const val KEY_THRESHOLD = "detection_threshold"
    }
}
