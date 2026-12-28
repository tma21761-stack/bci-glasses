package com.bci.glasses

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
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
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.roundToInt

/**
 * 多目标 SSVEP 选择实验（4 个频率）。
 *
 * 屏幕上同时显示 4 个不同频率的闪烁块（8.6 / 10 / 12 / 15 Hz）。App 持续对 4 个频率分别做 CCA，
 * 当某个频率的评分（EMA）超过阈值且明显高于第二名并持续若干窗口时，判定被试在注视该块：
 * - 被选中的块保持显示并高亮；
 * - 其他闪块渐隐消失（"看哪个闪块，其他闪块消失"）；
 * - 约 1.5 s 后恢复全部闪块，并要求被试移开视线（评分回落）后才重新就绪。
 *
 * 日志：files/ssvep_multi/multi_<时间>.jsonl（每秒状态、每次选择、恢复/重新就绪事件）。
 */
class MultiTargetSsvepActivity : Activity() {

    private data class TargetSpec(val label: String, val hz: Double)

    private val targetSpecs = listOf(
        TargetSpec("8.6 Hz", 60.0 / 7.0),
        TargetSpec("10 Hz", 10.0),
        TargetSpec("12 Hz", 12.0),
        TargetSpec("15 Hz", 15.0),
    )

    private lateinit var view: MultiTargetSsvepView
    private lateinit var settings: DeviceSettings
    private lateinit var liveSource: NeuracleTcpEegSource
    private lateinit var detector: SsvepCcaDetector
    private val handler = Handler(Looper.getMainLooper())
    private val occipitalSlots = PersonalCaptureSpec.OCCIPITAL_MODEL_SLOTS

    private var threshold = DEFAULT_THRESHOLD
    private val margin = DEFAULT_MARGIN
    private val ema = DoubleArray(targetSpecs.size)
    private var hasEma = false
    private var consecutive = 0
    private var state = MultiTargetSsvepView.STATE_ARMED
    private var armed = true
    private var selectedIndex = -1
    private var lastSelectedIndex = -1
    private var selectStartMs = 0L
    private var lastSelectAtMs = 0L
    private var trialCount = 0
    private var running = false
    private var lastStatusLogMs = 0L
    private var previewAtMs = 0L
    private var toneGenerator: ToneGenerator? = null
    private var controlActive = false
    private var controlIndex = 0
    private var controlFalseCount = 0
    private var controlTrialStartMs = 0L
    private var controlTrialHadTrigger = false
    private var controlButton: Button? = null
    private var algorithm = SsvepAlgorithm.CCA
    private var algorithmButton: Button? = null
    private var calibrationActive = false
    private var calibrationIndex = 0
    private var calibrationStartMs = 0L
    private val calibrationEpochs = Array(targetSpecs.size) { mutableListOf<Array<DoubleArray>>() }
    private var calibrationButton: Button? = null
    private var calibrationCueShown = false
    private var calibrationLastEpochMs = 0L
    private lateinit var trcaModel: SsvepTrcaModel

    private var experimentActive = false
    private var experimentStartMs = 0L
    private var corrections = 0
    private var lastCorrectedTrial = -1
    private var lastSelectionIndex = -1
    private var startButton: Button? = null
    private var endButton: Button? = null
    private var correctionButton: Button? = null

    private data class CuedTrial(val targetIndex: Int, val isControl: Boolean)
    private data class CuedResult(
        val index: Int,
        val isControl: Boolean,
        val target: Int,
        val selected: Int,
        val outcome: String,
        val latencyMs: Long,
    )

    private var cuedActive = false
    private var cuedTrials: List<CuedTrial> = emptyList()
    private var cuedIndex = 0
    private var cuedPhase = 0 // 0=准备 1=注视/检测 2=反馈
    private var cuedPhaseStartMs = 0L
    private var cuedTargetOnsetMs = 0L
    private var cuedTarget = -1
    private var cuedIsControl = false
    private var cuedSelected = -1
    private val cuedResults = mutableListOf<CuedResult>()
    private var cuedButton: Button? = null
    private var layoutButton: Button? = null
    private var freeButton: Button? = null
    private var settingsButton: Button? = null
    private var freeLayoutActive = false
    private var sceneLayout = 3 // 0=2×2，1=环形，3=3D 第一视角（上下左右）
    private var baselineActive = false
    private var baselineStartMs = 0L
    private val baselineSamples = mutableListOf<DoubleArray>()
    private var baselineLastTextSec = -1
    private val preprocessor = SignalPreprocessor(SAMPLE_RATE_HZ)
    private var lastArtifactLogMs = 0L
    private var demoActive = false
    private var demoStartMs = 0L
    private var demoCurrentCycle = -1
    private var demoSelectedCycle = -1
    private var lastDemoCycle = -1
    private var lastDemoTarget = -1
    private var windowCount = 0
    private var artifactCount = 0
    private var lastStatusText = ""
    private var lastScores = DoubleArray(4)
    private var lastBaselineP95 = 0.0
    private var candidateIndex = -1
    private var confirmStreak = 0
    private var abstainCount = 0
    private var lastConfidence = 0.0
    private var abstainCooldownUntil = 0L
    private var sceneTaskCount = 0
    private var sessionStartWallMs = 0L

    private lateinit var logDir: File
    private lateinit var sessionStamp: String
    private val algorithmLogFiles = mutableMapOf<String, File>()
    private var logAlgorithm = SsvepAlgorithm.CCA
    private lateinit var triggerLogger: TriggerLogger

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
        threshold = loadThreshold(algorithm)
        toneGenerator = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 60) }.getOrNull()
        liveSource = createSource(settings.profile)
        detector = SsvepCcaDetector(SAMPLE_RATE_HZ, WINDOW_SAMPLES, HARMONICS)
        trcaModel = SsvepTrcaModel(WINDOW_SAMPLES)
        // 频率组变了，旧 TRCA 模型不再适用：自动清掉，要求重新校准
        val freqTag = "8.5714,10,12,15"
        val prefs = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
        if (prefs.getInt("threshold_scale_version", 1) < 3) {
            prefs.edit()
                .remove("threshold_FBCCA")
                .remove("threshold_MSI")
                .remove("threshold_TRCA")
                .putInt("threshold_scale_version", 3)
                .apply()
            threshold = loadThreshold(algorithm)
        }
        if (prefs.getString("trca_freq_tag", "") != freqTag) {
            runCatching { File(trcaModelPath()).delete() }
            prefs.edit().putString("trca_freq_tag", freqTag).apply()
        } else if (prefs.getInt("trca_model_version", 1) < 2) {
            // TRCA 求解器修正过，旧模型不再兼容
            runCatching { File(trcaModelPath()).delete() }
            prefs.edit().putInt("trca_model_version", 2).apply()
        } else {
            runCatching { trcaModel.loadFromFile(trcaModelPath()) }
        }

        view = MultiTargetSsvepView(this).apply {
            targets = targetSpecs.map { MultiTargetSsvepView.Target(it.label, it.hz) }
            setRefreshRate(displayRefreshRate())
            setAlgorithm(algorithm.label)
            sceneLayout = getSharedPreferences(PREFERENCES, MODE_PRIVATE).getInt("scene_layout", 3)
            setSceneLayout(sceneLayout)
        }

        val root = FrameLayout(this)
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
        root.addView(buildButtonBar(), FrameLayout.LayoutParams(-1, dp(56), Gravity.BOTTOM))
        setContentView(root)

        setupLogger()
        updateExperimentButtons()
        view.renderStatus("连接中…", DoubleArray(targetSpecs.size), DoubleArray(targetSpecs.size), threshold, margin, 0)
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
        if (calibrationActive) stopCalibration()
        if (controlActive) stopControlExperiment()
        if (cuedActive) abortCuedTest()
        if (baselineActive) abortBaseline()
        if (demoActive) stopDemo()
        super.onPause()
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        if (::triggerLogger.isInitialized && experimentActive) {
            trigger(TriggerLogger.SESSION_END, "session_end", trial = trialCount)
        }
        logEvent("SESSION_END", JSONObject().put("trial_count", trialCount))
        runCatching { toneGenerator?.release() }
        toneGenerator = null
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
            text = "设置"
            isAllCaps = false
            settingsButton = this
            setOnClickListener {
                when {
                    baselineActive -> abortBaseline()
                    freeLayoutActive -> setFreeLayoutActive(false)
                    else -> showSettingsDialog()
                }
            }
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        bar.addView(Button(this).apply {
            text = "开始实验"
            isAllCaps = false
            startButton = this
            setOnClickListener { startExperiment() }
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        bar.addView(Button(this).apply {
            text = "结束实验"
            isAllCaps = false
            endButton = this
            isEnabled = false
            setOnClickListener { endExperiment() }
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        bar.addView(Button(this).apply {
            text = "纠错"
            isAllCaps = false
            correctionButton = this
            isEnabled = false
            setOnClickListener { markCorrection() }
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        bar.addView(Button(this).apply {
            text = "提示测试"
            isAllCaps = false
            cuedButton = this
            setOnClickListener { if (cuedActive) abortCuedTest() else startCuedTest() }
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        bar.addView(Button(this).apply {
            text = "重置"
            isAllCaps = false
            setOnClickListener {
                trialCount = 0
                state = MultiTargetSsvepView.STATE_ARMED
                armed = true
                consecutive = 0
                selectedIndex = -1
                previewAtMs = 0L
                view.markArmed()
                view.clearPreview()
                view.setLatency("")
                logEvent("RESET_BUTTON")
            }
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        return bar
    }

    private fun showSettingsDialog() {
        val layoutText = when (sceneLayout) {
            1 -> "环形"
            3 -> "3D 第一视角（上下左右）"
            else -> "2×2"
        }
        val items = arrayOf(
            "算法：${algorithm.label}",
            "场景布局：$layoutText（点击切换）",
            "阈值：%.2f（点击 -0.02）".format(threshold),
            "阈值：%.2f（点击 +0.02）".format(threshold),
            "阈值校准：静息 30 s 自动定阈值",
            "自由布局：${if (freeLayoutActive) "开" else "关"}",
            "校准模板：${if (calibrationActive) "进行中" else "开始"}",
            "对照实验（10 次不看）：${if (controlActive) "进行中" else "开始"}",
            "演示模式：${if (demoActive) "开" else "关"}（合成脑电，无需放大器）",
            "数据质量：查看（连接 / 帧率 / 伪迹 / 基线）",
            "导出数据：打包本次 trigger / 日志 / 汇总",
        )
        runCatching {
            AlertDialog.Builder(this)
                .setTitle("设置与模式")
                .setItems(items) { dialog, which ->
                    dialog.dismiss()
                    when (which) {
                        0 -> showAlgorithmDialog()
                        1 -> {
                            if (freeLayoutActive) setFreeLayoutActive(false)
                            sceneLayout = when (sceneLayout) {
                                0 -> 1
                                1 -> 3
                                else -> 0
                            }
                            view.setSceneLayout(sceneLayout)
                            getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit()
                                .putInt("scene_layout", sceneLayout).apply()
                            logEvent("LAYOUT_CHANGE", JSONObject().put("layout", sceneLayout))
                        }
                        2 -> adjustThreshold(-0.02)
                        3 -> adjustThreshold(+0.02)
                        4 -> startBaseline()
                        5 -> setFreeLayoutActive(!freeLayoutActive)
                        6 -> if (calibrationActive) stopCalibration() else startCalibration()
                        7 -> if (controlActive) stopControlExperiment() else startControlExperiment()
                        8 -> if (demoActive) stopDemo() else startDemo()
                        9 -> showQualityDialog()
                        10 -> exportSessionData()
                    }
                }
                .setNegativeButton("关闭", null)
                .show()
        }
    }

    private fun latencyKey(algo: SsvepAlgorithm): String = "lat_${algo.name}"

    private fun loadLatencies(algo: SsvepAlgorithm): List<Long> {
        val raw = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
            .getString(latencyKey(algo), "") ?: ""
        return raw.split(',').mapNotNull { it.trim().toLongOrNull() }
    }

    private fun appendLatency(algo: SsvepAlgorithm, milliseconds: Long) {
        if (milliseconds <= 0) return
        val list = loadLatencies(algo).toMutableList()
        list.add(milliseconds)
        while (list.size > 20) list.removeAt(0)
        getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit()
            .putString(latencyKey(algo), list.joinToString(","))
            .apply()
    }

    private fun latencySummary(algo: SsvepAlgorithm): String {
        val list = loadLatencies(algo).filter { it > 0 }
        if (list.isEmpty()) return "暂无"
        val avg = list.average() / 1000.0
        return "n=${list.size}，平均 %.1fs".format(avg)
    }

    private fun dynamicRequiredWindows(excess: Double): Int = when {
        excess >= 0.12 -> 2
        excess >= 0.06 -> 3
        else -> REQUIRED_CONSECUTIVE
    }

    /**
     * 经验置信度（0~1）：阈值超出量 + 与第二名的余量；后续用真实校准数据做概率校准。
     * 高置信度直接抓，中置信度要求额外驻留确认，低置信度拒识。
     */
    private fun confidenceOf(top: Int, second: Double): Double {
        if (top < 0) return 0.0
        val excess = (ema[top] - threshold) / 0.20
        val marginValue = (ema[top] - second) / (margin * 2.0)
        val e = excess.coerceIn(0.0, 1.0)
        val m = marginValue.coerceIn(0.0, 1.0)
        return (0.65 * e + 0.35 * m).coerceIn(0.0, 1.0)
    }

    private fun buildExperimentPanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.argb(215, 22, 30, 36))
                cornerRadius = dp(10).toFloat()
            }
        }
        fun addButton(text: String, onClick: () -> Unit): Button {
            val button = Button(this).apply {
                this.text = text
                isAllCaps = false
                textSize = 12f
                setOnClickListener { onClick() }
            }
            val params = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44))
            params.topMargin = dp(4)
            panel.addView(button, params)
            return button
        }
        startButton = addButton("开始实验") { startExperiment() }
        endButton = addButton("结束实验") { endExperiment() }
        endButton?.isEnabled = false
        correctionButton = addButton("纠错") { markCorrection() }
        correctionButton?.isEnabled = false
        cuedButton = addButton("提示测试") {
            if (cuedActive) abortCuedTest() else startCuedTest()
        }
        layoutButton = addButton(if (sceneLayout == 1) "布局: 环形" else "布局: 2×2") {
            if (freeLayoutActive) setFreeLayoutActive(false)
            sceneLayout = if (sceneLayout == 1) 0 else 1
            view.setSceneLayout(sceneLayout)
            getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit()
                .putInt("scene_layout", sceneLayout).apply()
            layoutButton?.text = if (sceneLayout == 1) "布局: 环形" else "布局: 2×2"
            logEvent("LAYOUT_CHANGE", JSONObject().put("layout", sceneLayout))
        }
        freeButton = addButton("自由布局") {
            setFreeLayoutActive(!freeLayoutActive)
        }
        return panel
    }

    /** 自由布局是独立的场景模式：可拖动闪块；提示测试/对照/校准暂停，避免影响正式实验。 */
    private fun setFreeLayoutActive(enabled: Boolean) {
        if (enabled == freeLayoutActive) return
        if (enabled) {
            if (experimentActive) {
                experimentActive = false
                state = MultiTargetSsvepView.STATE_WAIT_REARM
                armed = false
            }
            if (cuedActive) abortCuedTest()
            if (controlActive) stopControlExperiment()
            if (calibrationActive) stopCalibration()
            if (baselineActive) abortBaseline()
            if (demoActive) stopDemo()
            freeLayoutActive = true
            view.setFreeLayout(true)
            freeButton?.text = "退出自由布局"
            settingsButton?.text = "退出自由布局"
            logEvent("FREELAYOUT_START")
            runCatching { Toast.makeText(this, "拖动闪块调整位置；点开始实验后机械臂抓取", Toast.LENGTH_SHORT).show() }
        } else {
            freeLayoutActive = false
            view.setFreeLayout(false)
            view.setSceneLayout(sceneLayout)
            freeButton?.text = "自由布局"
            settingsButton?.text = "设置"
            logEvent("FREELAYOUT_END")
        }
        updateExperimentButtons()
    }

    private fun updateExperimentButtons() {
        startButton?.isEnabled = !experimentActive && !cuedActive && !baselineActive && !demoActive
        endButton?.isEnabled = experimentActive && !cuedActive && !baselineActive && !demoActive
        correctionButton?.isEnabled = experimentActive && !cuedActive && !baselineActive && !demoActive &&
            lastSelectionIndex >= 0 && lastCorrectedTrial != trialCount
        cuedButton?.isEnabled = !freeLayoutActive && !baselineActive && !demoActive
        calibrationButton?.isEnabled = !freeLayoutActive && !demoActive
        controlButton?.isEnabled = !freeLayoutActive && !demoActive
        freeButton?.isEnabled = !demoActive
        view.setModeText(currentModeText())
    }

    /** 静息基线校准：30 s 不看闪块，按 EMA 分数的 p95 自动定当前算法阈值。 */
    private fun startBaseline() {
        if (baselineActive) return
        if (demoActive) {
            runCatching { Toast.makeText(this, "请先关闭演示模式，再做静息基线", Toast.LENGTH_SHORT).show() }
            return
        }
        if (experimentActive) {
            experimentActive = false
            state = MultiTargetSsvepView.STATE_WAIT_REARM
            armed = false
        }
        if (cuedActive) abortCuedTest()
        if (controlActive) stopControlExperiment()
        if (calibrationActive) stopCalibration()
        if (freeLayoutActive) setFreeLayoutActive(false)
        baselineActive = true
        baselineStartMs = SystemClock.elapsedRealtime()
        baselineSamples.clear()
        baselineLastTextSec = -1
        hasEma = false
        ema.fill(0.0)
        consecutive = 0
        state = MultiTargetSsvepView.STATE_ARMED
        armed = true
        selectedIndex = -1
        view.markArmed()
        view.clearPreview()
        view.setLatency("")
        view.resetArm()
        view.setControlMode(true, "基线校准 · 请看向中央十字，不要看闪块（准备 2 秒）")
        settingsButton?.text = "停止基线"
        updateExperimentButtons()
        logEvent(
            "BASELINE_START",
            JSONObject()
                .put("seconds", 30)
                .put("algorithm", algorithm.label)
                .put("threshold", round3(threshold)),
        )
        runCatching { Toast.makeText(this, "保持不看闪块 30 秒；再点一次按钮可中止", Toast.LENGTH_LONG).show() }
    }

    private fun handleBaseline(scores: DoubleArray, artifact: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - baselineStartMs
        if (!hasEma) {
            scores.copyInto(ema)
            hasEma = true
        } else {
            for (i in ema.indices) ema[i] = ema[i] * EMA_OLD + scores[i] * EMA_NEW
        }
        if (elapsed < 2_000) return
        if (artifact) return
        val sec = (elapsed / 1000).toInt()
        if (sec != baselineLastTextSec) {
            baselineLastTextSec = sec
            val remain = (30 - sec).coerceAtLeast(0)
            view.setControlMode(true, "基线校准 · 请看向中央十字（剩余 ${remain} s）")
        }
        baselineSamples.add(ema.copyOf())
        if (elapsed >= 30_000) finishBaseline()
    }

    private fun finishBaseline() {
        if (!baselineActive) return
        baselineActive = false
        settingsButton?.text = "设置"
        view.setControlMode(false, "")
        updateExperimentButtons()
        if (baselineSamples.size < 100) {
            logEvent("BASELINE_FAILED", JSONObject().put("samples", baselineSamples.size))
            runCatching {
                AlertDialog.Builder(this)
                    .setTitle("基线校准失败")
                    .setMessage("有效样本太少（${baselineSamples.size}）。请确认 App 已 connected 后重试。")
                    .setPositiveButton("确定", null)
                    .show()
            }
            return
        }
        val n = targetSpecs.size
        val p95 = DoubleArray(n)
        val means = DoubleArray(n)
        for (f in 0 until n) {
            val values = baselineSamples.map { it[f] }.sorted()
            means[f] = values.average()
            p95[f] = values[((values.size - 1) * 0.95).toInt()]
        }
        val old = threshold
        val maxP95 = p95.maxOrNull() ?: 0.0
        lastBaselineP95 = maxP95
        threshold = (maxP95 + 0.04).coerceIn(0.15, 0.85)
        getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit()
            .putFloat("threshold_${algorithm.name}", threshold.toFloat()).apply()
        logEvent(
            "BASELINE_DONE",
            JSONObject()
                .put("algorithm", algorithm.label)
                .put("samples", baselineSamples.size)
                .put("old_threshold", round3(old))
                .put("new_threshold", round3(threshold))
                .put("p95", JSONArray().apply { p95.forEach { put(round3(it)) } })
                .put("mean", JSONArray().apply { means.forEach { put(round3(it)) } }),
        )
        runCatching {
            AlertDialog.Builder(this)
                .setTitle("静息基线校准完成")
                .setMessage(
                    "样本：${baselineSamples.size} 个窗口（约 28 s）\n" +
                        "各频率 p95：${p95.joinToString(" / ") { "%.2f".format(it) }}\n" +
                        "阈值：%.2f → %.2f\n\n已保存为 ${algorithm.label} 的阈值。".format(old, threshold),
                )
                .setPositiveButton("确定", null)
                .show()
        }
    }

    private fun abortBaseline() {
        if (!baselineActive) return
        baselineActive = false
        settingsButton?.text = "设置"
        view.setControlMode(false, "")
        logEvent("BASELINE_ABORT")
        updateExperimentButtons()
    }

    /** 内置演示：不依赖放大器/PC，自动循环 8.6→10→12→15 Hz 合成脑电。 */
    private fun startDemo() {
        if (demoActive) return
        if (experimentActive) {
            experimentActive = false
            state = MultiTargetSsvepView.STATE_WAIT_REARM
            armed = false
        }
        if (baselineActive) abortBaseline()
        if (cuedActive) abortCuedTest()
        if (controlActive) stopControlExperiment()
        if (calibrationActive) stopCalibration()
        if (freeLayoutActive) setFreeLayoutActive(false)
        demoActive = true
        demoStartMs = SystemClock.elapsedRealtime()
        demoCurrentCycle = -1
        demoSelectedCycle = -1
        lastDemoCycle = -1
        lastDemoTarget = -1
        logEvent("DEMO_START", JSONObject().put("algorithm", algorithm.label))
        startExperiment()
        updateExperimentButtons()
        runCatching { Toast.makeText(this, "演示模式：合成脑电，自动循环 8.6→10→12→15 Hz", Toast.LENGTH_LONG).show() }
    }

    private fun stopDemo() {
        if (!demoActive) return
        demoActive = false
        experimentActive = false
        state = MultiTargetSsvepView.STATE_WAIT_REARM
        armed = false
        view.markArmed()
        view.clearPreview()
        view.setLatency("")
        logEvent("DEMO_STOP")
        updateExperimentButtons()
    }

    private fun showQualityDialog() {
        val conn = if (demoActive) {
            "演示模式（内置合成脑电，不依赖放大器）"
        } else {
            lastStatusText.ifEmpty { liveSource.statusSnapshot(WINDOW_SECONDS).sourceStatus }
        }
        val artifactRate = if (windowCount > 0) artifactCount * 100.0 / windowCount else 0.0
        val refresh = displayRefreshRate()
        val quality = when {
            demoActive -> "演示模式：合成数据，仅用于自检/演示"
            !conn.startsWith("connected") -> "未连接/正在缓冲：不要开始实验"
            artifactRate > 20.0 -> "伪迹率偏高：检查电极、让被试放松/少眨眼"
            lastBaselineP95 <= 0.0 -> "建议先做静息基线，再重新评估阈值"
            else -> "良好：连接正常、伪迹率低、已做静息基线"
        }
        val scoresText = targetSpecs.indices.joinToString("   ") { i ->
            "%s %.2f".format(targetSpecs[i].label, lastScores.getOrElse(i) { 0.0 })
        }
        val text = buildString {
            append("连接：$conn\n")
            append("算法：${algorithm.label}　阈值：%.2f\n".format(threshold))
            append("采样：1000 Hz · 8+1 · map5\n")
            append("显示刷新率：${if (refresh > 0) "%.1f Hz".format(refresh) else "未知"}\n")
            append("窗口数：$windowCount　伪迹窗口：$artifactCount（%.1f%%）\n".format(artifactRate))
            append("最近分数：$scoresText\n")
            append("静息基线 p95：${if (lastBaselineP95 > 0) "%.2f".format(lastBaselineP95) else "未校准"}\n\n")
            append("结论：$quality")
        }
        runCatching {
            AlertDialog.Builder(this)
                .setTitle("数据质量 / 自检")
                .setMessage(text)
                .setPositiveButton("确定", null)
                .show()
        }
    }

    private fun layoutName(): String = when {
        freeLayoutActive -> "free"
        sceneLayout == 1 -> "ring"
        sceneLayout == 3 -> "3d_first_person"
        else -> "2x2"
    }

    private fun currentModeText(): String = when {
        baselineActive -> "静息基线"
        calibrationActive -> "校准模板"
        cuedActive -> "提示测试"
        controlActive -> "对照实验"
        demoActive -> "演示模式"
        freeLayoutActive -> "自由布局"
        experimentActive -> "自由场景"
        else -> "待机"
    }

    /** 把本次会话的 trigger / 日志 / 汇总 JSON 打成 ZIP（BDF 仍在 Recorder 目录）。 */
    private fun exportSessionData() {
        val dir = File(filesDir, "ssvep_multi").apply { mkdirs() }
        val zip = File(dir, "export_$sessionStamp.zip")
        val since = sessionStartWallMs - 5_000L
        val summaries = dir.listFiles()?.filter { f ->
            f.isFile && f.lastModified() >= since &&
                (f.name.startsWith("cued_") || f.name.startsWith("experiment_") || f.name.startsWith("control_"))
        }?.sortedBy { it.name } ?: emptyList()
        val logs = dir.listFiles()?.filter { f ->
            f.isFile && f.name.startsWith("multi_${sessionStamp}_") && f.extension == "jsonl"
        }?.sortedBy { it.name } ?: emptyList()
        val triggerFile = File(dir, "trigger_$sessionStamp.csv")
        val files = buildList {
            if (triggerFile.exists()) add(triggerFile)
            addAll(logs)
            addAll(summaries)
        }
        val manifest = JSONObject()
            .put("participant", ExperimentMeta.PARTICIPANT_ID)
            .put("session_id", sessionStamp)
            .put("app_version", ExperimentMeta.APP_VERSION)
            .put("exported_at_wall_ms", System.currentTimeMillis())
            .put("threshold", round3(threshold))
            .put("layout", layoutName())
            .put("baseline_p95", round3(lastBaselineP95))
            .put("demo", demoActive)
            .put("files", JSONArray().apply { files.forEach { put(it.name) } })
            .put("note", "BDF is in Recorder folder, not included in this zip")
        runCatching {
            ZipOutputStream(FileOutputStream(zip)).use { zos ->
                zos.putNextEntry(ZipEntry("manifest_$sessionStamp.json"))
                zos.write(manifest.toString().toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                val buffer = ByteArray(8192)
                for (file in files) {
                    zos.putNextEntry(ZipEntry(file.name))
                    FileInputStream(file).use { input ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n <= 0) break
                            zos.write(buffer, 0, n)
                        }
                    }
                    zos.closeEntry()
                }
            }
            logEvent(
                "EXPORT_DATA",
                JSONObject().put("path", zip.absolutePath).put("files", files.size),
            )
            AlertDialog.Builder(this)
                .setTitle("导出完成")
                .setMessage(
                    "已打包 ${files.size} 个文件：\n${zip.absolutePath}\n\n" +
                        "BDF 不在这个包里，需要从 Recorder 的 Recorder记录 目录单独取。\n" +
                        "拉取命令：adb pull \"$zip\" .",
                )
                .setPositiveButton("确定", null)
                .show()
        }.onFailure { error ->
            runCatching {
                AlertDialog.Builder(this)
                    .setTitle("导出失败")
                    .setMessage(error.message ?: "未知错误")
                    .setPositiveButton("确定", null)
                    .show()
            }
        }
    }

    private fun startExperiment() {
        if (experimentActive) return
        if (baselineActive) abortBaseline()
        if (cuedActive) abortCuedTest()
        if (controlActive) stopControlExperiment()
        if (calibrationActive) stopCalibration()
        experimentActive = true
        experimentStartMs = SystemClock.elapsedRealtime()
        trialCount = 0
        corrections = 0
        sceneTaskCount = 0
        view.setTaskCount(0)
        lastCorrectedTrial = -1
        lastSelectionIndex = -1
        hasEma = false
        ema.fill(0.0)
        state = MultiTargetSsvepView.STATE_ARMED
        armed = true
        consecutive = 0
        selectedIndex = -1
        previewAtMs = 0L
        candidateIndex = -1
        confirmStreak = 0
        abstainCooldownUntil = 0L
        lastConfidence = 0.0
        view.markArmed()
        view.clearPreview()
        view.setLatency("")
        view.setHintOverride("")
        updateExperimentButtons()
        logEvent(
            "EXPERIMENT_START",
            JSONObject()
                .put("algorithm", algorithm.label)
                .put("threshold", round3(threshold))
                .put("layout", layoutName()),
        )
        trigger(TriggerLogger.SESSION_START, "session_start")
        trigger(TriggerLogger.TRIAL_START, "trial_start", trial = 0)
        runCatching { Toast.makeText(this, "实验开始", Toast.LENGTH_SHORT).show() }
    }

    private fun endExperiment() {
        if (!experimentActive) return
        val durationMs = SystemClock.elapsedRealtime() - experimentStartMs
        experimentActive = false
        state = MultiTargetSsvepView.STATE_WAIT_REARM
        armed = false
        view.markArmed()
        updateExperimentButtons()
        logEvent(
            "EXPERIMENT_END",
            JSONObject()
                .put("algorithm", algorithm.label)
                .put("threshold", round3(threshold))
                .put("duration_ms", durationMs)
                .put("trials", trialCount)
                .put("corrections", corrections)
                .put("accuracy_percent", if (trialCount > 0) {
                    round3((trialCount - corrections) * 100.0 / trialCount)
                } else {
                    0.0
                }),
        )
        trigger(TriggerLogger.SESSION_END, "session_end", trial = trialCount)
        runCatching { saveExperimentSummary(durationMs) }
        runCatching {
            AlertDialog.Builder(this)
                .setTitle("实验结束")
                .setMessage(
                    "算法：${algorithm.label}\n" +
                        "选择次数：$trialCount\n" +
                        "纠错次数：$corrections\n" +
                        "用时：%.1f s".format(durationMs / 1000.0),
                )
                .setPositiveButton("确定", null)
                .show()
        }
    }

    private fun markCorrection() {
        if (!experimentActive) {
            runCatching { Toast.makeText(this, "请先开始实验", Toast.LENGTH_SHORT).show() }
            return
        }
        if (lastSelectionIndex < 0 || lastCorrectedTrial == trialCount) {
            runCatching { Toast.makeText(this, "没有可纠正的选择", Toast.LENGTH_SHORT).show() }
            return
        }
        corrections++
        lastCorrectedTrial = trialCount
        correctionButton?.isEnabled = false
        val correctedLabel = targetSpecs.getOrNull(lastSelectionIndex)?.label ?: ""
        var undone = false
        if (state == MultiTargetSsvepView.STATE_SELECTED) {
            // 抓取/搬运还没结束时撤销：机械臂回待机，场景不执行本次动作
            state = MultiTargetSsvepView.STATE_ARMED
            armed = true
            selectedIndex = -1
            previewAtMs = 0L
            candidateIndex = -1
            confirmStreak = 0
            view.markArmed()
            view.setLatency("")
            view.setHintOverride("已撤销本次抓取，请重新注视目标")
            undone = true
        }
        logEvent(
            "CORRECTION",
            JSONObject()
                .put("trial", trialCount)
                .put("selected_index", lastSelectionIndex)
                .put("selected_label", correctedLabel)
                .put("undone", undone),
        )
        trigger(
            TriggerLogger.CORRECTION,
            "correction",
            trial = trialCount,
            target = correctedLabel,
        )
        runCatching {
            Toast.makeText(
                this,
                if (undone) "已撤销本次抓取并标记为错误" else "已标记第 $trialCount 次选择为错误",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun saveExperimentSummary(durationMs: Long) {
        val dir = File(filesDir, "ssvep_multi").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        File(dir, "experiment_${algorithm.label}_$stamp.json").writeText(
            JSONObject()
                .put("participant", ExperimentMeta.PARTICIPANT_ID)
                .put("session_id", sessionStamp)
                .put("app_version", ExperimentMeta.APP_VERSION)
                .put("algorithm", algorithm.label)
                .put("threshold", round3(threshold))
                .put("layout", layoutName())
                .put("baseline_p95", round3(lastBaselineP95))
                .put("duration_ms", durationMs)
                .put("trials", trialCount)
                .put("corrections", corrections)
                .put("accuracy_percent", if (trialCount > 0) {
                    round3((trialCount - corrections) * 100.0 / trialCount)
                } else {
                    0.0
                })
                .toString(),
        )
    }

    private fun beep() {
        runCatching { toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP, 120) }
    }

    private fun showAlgorithmDialog() {
        // FBCCA / MSI / TRCA 目前还没通过真实数据验证，先只开放 CCA，避免影响正式实验
        val algorithms = listOf(SsvepAlgorithm.CCA)
        val labels = arrayOf("CCA（当前唯一可用）")
        runCatching {
            AlertDialog.Builder(this)
                .setTitle("选择检测算法")
                .setMessage("FBCCA / MSI / TRCA 暂未通过真实数据验证，已暂时隐藏；当前仅 CCA 可用。")
                .setSingleChoiceItems(labels, 0) { dialog, _ ->
                    applyAlgorithm(algorithms[0])
                    dialog.dismiss()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun applyAlgorithm(chosen: SsvepAlgorithm) {
        if (algorithm == chosen) return
        val previous = algorithm
        logEvent(
            "ALGORITHM_CHANGE",
            JSONObject().put("from", previous.label).put("to", chosen.label),
        )
        algorithm = chosen
        logAlgorithm = chosen
        threshold = loadThreshold(algorithm)
        algorithmButton?.text = "算法: ${algorithm.label}"
        view.setAlgorithm(algorithm.label)
        logEvent(
            "ALGORITHM_CHANGE",
            JSONObject()
                .put("from", previous.label)
                .put("to", chosen.label)
                .put("threshold", round3(threshold)),
        )
    }

    private fun showNeedCalibrationDialog() {
        runCatching {
            AlertDialog.Builder(this)
                .setTitle("TRCA 需要校准")
                .setMessage("请先点「校准模板」，按提示依次注视 4 个频率各 8 秒。")
                .setPositiveButton("确定", null)
                .show()
        }
    }

    private fun startControlExperiment() {
        if (controlActive) return
        if (freeLayoutActive) {
            runCatching { Toast.makeText(this, "请先退出自由布局，再开始对照实验", Toast.LENGTH_SHORT).show() }
            return
        }
        if (demoActive) {
            runCatching { Toast.makeText(this, "请先关闭演示模式，再开始对照实验", Toast.LENGTH_SHORT).show() }
            return
        }
        if (baselineActive) abortBaseline()
        controlActive = true
        controlIndex = 0
        controlFalseCount = 0
        controlButton?.text = "停止对照"
        logEvent(
            "CONTROL_START",
            JSONObject()
                .put("trials", CONTROL_TRIALS)
                .put("trial_ms", CONTROL_TRIAL_MS)
                .put("threshold", round3(threshold)),
        )
        beginControlTrial()
    }

    private fun beginControlTrial() {
        if (!controlActive) return
        if (controlIndex >= CONTROL_TRIALS) {
            finishControlExperiment()
            return
        }
        controlTrialStartMs = SystemClock.elapsedRealtime()
        controlTrialHadTrigger = false
        state = MultiTargetSsvepView.STATE_ARMED
        armed = true
        consecutive = 0
        selectedIndex = -1
        previewAtMs = 0L
        hasEma = false
        ema.fill(0.0)
        view.markArmed()
        view.clearPreview()
        view.setLatency("")
        view.setControlMode(
            true,
            "对照 %d/%d · 请看向中央十字，不要看闪块".format(controlIndex + 1, CONTROL_TRIALS),
        )
        logEvent("CONTROL_TRIAL_START", JSONObject().put("index", controlIndex + 1))
        trigger(TriggerLogger.TRIAL_START, "trial_start", trial = controlIndex + 1)
    }

    private fun finishControlExperiment() {
        controlActive = false
        controlButton?.text = "对照实验"
        view.setControlMode(false, "")
        view.setLatency("")
        val rate = if (CONTROL_TRIALS > 0) controlFalseCount * 100.0 / CONTROL_TRIALS else 0.0
        logEvent(
            "CONTROL_END",
            JSONObject()
                .put("trials", CONTROL_TRIALS)
                .put("false_triggers", controlFalseCount)
                .put("false_rate_percent", round3(rate)),
        )
        runCatching { saveControlSummary(controlFalseCount, rate) }
        runCatching {
            AlertDialog.Builder(this)
                .setTitle("对照实验完成")
                .setMessage(
                    "共 %d 次“不看闪块”试次\n误触发：%d 次\n误触率：%.1f%%".format(
                        CONTROL_TRIALS, controlFalseCount, rate,
                    ),
                )
                .setPositiveButton("确定", null)
                .show()
        }
    }

    private fun stopControlExperiment() {
        controlActive = false
        controlButton?.text = "对照实验"
        view.setControlMode(false, "")
        view.setLatency("")
        view.markArmed()
        logEvent("CONTROL_STOP")
    }

    private fun saveControlSummary(falseCount: Int, rate: Double) {
        val dir = File(filesDir, "ssvep_multi").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        File(dir, "control_${algorithm.label}_$stamp.json").writeText(
            JSONObject()
                .put("participant", ExperimentMeta.PARTICIPANT_ID)
                .put("session_id", sessionStamp)
                .put("app_version", ExperimentMeta.APP_VERSION)
                .put("algorithm", algorithm.label)
                .put("baseline_p95", round3(lastBaselineP95))
                .put("trials", CONTROL_TRIALS)
                .put("trial_ms", CONTROL_TRIAL_MS)
                .put("false_triggers", falseCount)
                .put("false_rate_percent", round3(rate))
                .put("threshold", round3(threshold))
                .put("margin", round3(margin))
                .toString(),
        )
    }

    private fun adjustThreshold(delta: Double) {
        threshold = (threshold + delta).coerceIn(0.05, 0.95)
        getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit()
            .putFloat("threshold_${algorithm.name}", threshold.toFloat()).apply()
        logEvent(
            "THRESHOLD_CHANGE",
            JSONObject().put("threshold", round3(threshold)).put("algorithm", algorithm.label),
        )
    }

    private fun defaultThreshold(algo: SsvepAlgorithm): Double = when (algo) {
        SsvepAlgorithm.CCA -> 0.32
        SsvepAlgorithm.FBCCA -> 0.30
        SsvepAlgorithm.MSI -> 0.30
        SsvepAlgorithm.TRCA -> 0.25
    }

    private fun loadThreshold(algo: SsvepAlgorithm): Double {
        val preferences = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
        val fallback = if (algo == SsvepAlgorithm.CCA) {
            preferences.getFloat(KEY_THRESHOLD, DEFAULT_THRESHOLD.toFloat()).toDouble()
        } else {
            defaultThreshold(algo)
        }
        return preferences.getFloat("threshold_${algo.name}", fallback.toFloat()).toDouble()
    }

    private fun trcaModelPath(): String =
        File(File(filesDir, "ssvep_multi").apply { mkdirs() }, "trca_model.json").absolutePath

    private fun startCalibration() {
        if (calibrationActive || controlActive) return
        if (freeLayoutActive) {
            runCatching { Toast.makeText(this, "请先退出自由布局，再开始校准", Toast.LENGTH_SHORT).show() }
            return
        }
        if (demoActive) {
            runCatching { Toast.makeText(this, "请先关闭演示模式，再开始校准", Toast.LENGTH_SHORT).show() }
            return
        }
        if (baselineActive) abortBaseline()
        if (!liveSource.statusSnapshot(WINDOW_SECONDS).dataAvailable) {
            runCatching {
                AlertDialog.Builder(this)
                    .setTitle("没有数据")
                    .setMessage("请先确认 App 状态是 connected，再开始校准。")
                    .setPositiveButton("确定", null)
                    .show()
            }
            return
        }
        calibrationActive = true
        calibrationIndex = 0
        calibrationEpochs.forEach { it.clear() }
        calibrationButton?.text = "停止校准"
        logEvent("CALIBRATION_START", JSONObject().put("targets", targetSpecs.size))
        beginCalibrationTarget()
    }

    private fun beginCalibrationTarget() {
        if (!calibrationActive) return
        if (calibrationIndex >= targetSpecs.size) {
            finishCalibration()
            return
        }
        calibrationStartMs = SystemClock.elapsedRealtime()
        calibrationCueShown = false
        calibrationLastEpochMs = 0L
        calibrationEpochs[calibrationIndex].clear()
        view.setCalibrationMode(
            true,
            calibrationIndex,
            "校准 ${calibrationIndex + 1}/${targetSpecs.size} · 请看 ${targetSpecs[calibrationIndex].label}（准备 2 秒）",
        )
        logEvent("CALIBRATION_TARGET_START", JSONObject().put("index", calibrationIndex + 1))
        trigger(TriggerLogger.TRIAL_START, "trial_start", trial = calibrationIndex + 1,
            target = targetSpecs[calibrationIndex].label)
        trigger(
            TriggerLogger.TARGET_ONSET_BASE + calibrationIndex,
            "target_onset",
            trial = calibrationIndex + 1,
            target = targetSpecs[calibrationIndex].label,
        )
    }

    private fun handleCalibration(channels: Array<DoubleArray>, now: Long, artifact: Boolean = false) {
        val elapsed = now - calibrationStartMs
        if (!calibrationCueShown && elapsed >= 2_000) {
            calibrationCueShown = true
            view.setCalibrationMode(
                true,
                calibrationIndex,
                "校准 ${calibrationIndex + 1}/${targetSpecs.size} · 保持注视 ${targetSpecs[calibrationIndex].label}",
            )
        }
        val current = calibrationEpochs[calibrationIndex]
        // 前 2 秒为准备期；之后每隔约 1 秒取一个非重叠窗口；12 秒结束
        if (elapsed in 2_000..11_000 && current.size < 10 &&
            !artifact &&
            (calibrationLastEpochMs == 0L || now - calibrationLastEpochMs >= 950)
        ) {
            current.add(Array(channels.size) { ch -> channels[ch].copyOf() })
            calibrationLastEpochMs = now
        }
        if (elapsed >= 12_000) {
            logEvent(
                "CALIBRATION_TARGET_END",
                JSONObject()
                    .put("index", calibrationIndex + 1)
                    .put("epochs", current.size),
            )
            trigger(
                TriggerLogger.TRIAL_END,
                "trial_end",
                trial = calibrationIndex + 1,
                target = targetSpecs[calibrationIndex].label,
            )
            calibrationIndex++
            if (calibrationIndex >= targetSpecs.size) finishCalibration() else beginCalibrationTarget()
        }
    }

    private fun finishCalibration() {
        calibrationActive = false
        calibrationButton?.text = "校准模板"
        view.setCalibrationMode(false, -1, "")
        val ok = trcaModel.fit(calibrationEpochs.map { it.toList() })
        if (ok) {
            runCatching { trcaModel.saveToFile(trcaModelPath()) }
            applyAlgorithm(SsvepAlgorithm.TRCA)
            val counts = calibrationEpochs.map { it.size }
            logEvent(
                "CALIBRATION_DONE",
                JSONObject().put("algorithm", "TRCA").put("epochs", JSONArray(counts)),
            )
            runCatching {
                AlertDialog.Builder(this)
                    .setTitle("TRCA 校准完成")
                    .setMessage("每类模板段数：${counts.joinToString(" / ")}\n已自动切换到 TRCA。")
                    .setPositiveButton("确定", null)
                    .show()
            }
        } else {
            logEvent("CALIBRATION_FAILED")
            runCatching {
                AlertDialog.Builder(this)
                    .setTitle("校准失败")
                    .setMessage("采集段数不足或数据质量太差，请重试（每段需至少 2 段）。")
                    .setPositiveButton("确定", null)
                    .show()
            }
        }
    }

    private fun stopCalibration() {
        calibrationActive = false
        calibrationButton?.text = "校准模板"
        view.setCalibrationMode(false, -1, "")
        logEvent("CALIBRATION_STOP")
    }

    private fun startCuedTest() {
        if (cuedActive) return
        if (freeLayoutActive) {
            runCatching { Toast.makeText(this, "请先退出自由布局，再开始提示测试", Toast.LENGTH_SHORT).show() }
            return
        }
        if (demoActive) {
            runCatching { Toast.makeText(this, "请先关闭演示模式，再开始提示测试", Toast.LENGTH_SHORT).show() }
            return
        }
        if (baselineActive) abortBaseline()
        if (experimentActive) {
            experimentActive = false
            state = MultiTargetSsvepView.STATE_WAIT_REARM
            armed = false
        }
        if (controlActive) stopControlExperiment()
        if (calibrationActive) stopCalibration()
        cuedActive = true
        cuedButton?.text = "停止测试"
        val trials = mutableListOf<CuedTrial>()
        for (i in 0 until CUED_GAZE_TRIALS) trials.add(CuedTrial(i % targetSpecs.size, false))
        repeat(CUED_CONTROL_TRIALS) { trials.add(CuedTrial(-1, true)) }
        Collections.shuffle(trials)
        cuedTrials = trials
        cuedIndex = 0
        cuedResults.clear()
        hasEma = false
        ema.fill(0.0)
        consecutive = 0
        selectedIndex = -1
        state = MultiTargetSsvepView.STATE_ARMED
        armed = true
        view.clearPreview()
        view.setLatency("")
        updateExperimentButtons()
        logEvent(
            "CUED_START",
            JSONObject()
                .put("trials", trials.size)
                .put("gaze_trials", CUED_GAZE_TRIALS)
                .put("control_trials", CUED_CONTROL_TRIALS)
                .put("algorithm", algorithm.label)
                .put("threshold", round3(threshold)),
        )
        trigger(TriggerLogger.SESSION_START, "session_start")
        beginCuedTrial()
    }

    private fun beginCuedTrial() {
        if (!cuedActive) return
        if (cuedIndex >= cuedTrials.size) {
            finishCuedTest()
            return
        }
        val trial = cuedTrials[cuedIndex]
        cuedTarget = trial.targetIndex
        cuedIsControl = trial.isControl
        cuedSelected = -1
        cuedPhase = 0
        cuedPhaseStartMs = SystemClock.elapsedRealtime()
        hasEma = false
        ema.fill(0.0)
        consecutive = 0
        state = MultiTargetSsvepView.STATE_ARMED
        armed = true
        selectedIndex = -1
        view.resetArm()
        val label = if (trial.isControl) "" else targetSpecs[trial.targetIndex].label
        val text = if (trial.isControl) {
            "第 ${cuedIndex + 1}/${cuedTrials.size} 次 · 准备（看向中央十字）"
        } else {
            "第 ${cuedIndex + 1}/${cuedTrials.size} 次 · 准备：请注视 $label"
        }
        view.setTestMode(true, text, if (trial.isControl) -1 else trial.targetIndex, trial.isControl, false)
        trigger(TriggerLogger.TRIAL_START, "trial_start", trial = cuedIndex + 1, target = label)
    }

    private fun handleCued(scores: DoubleArray, now: Long) {
        val trial = cuedTrials.getOrNull(cuedIndex) ?: return
        val label = if (trial.isControl) "" else targetSpecs[trial.targetIndex].label
        when (cuedPhase) {
            0 -> {
                if (now - cuedPhaseStartMs >= CUED_PREP_MS) {
                    cuedPhase = 1
                    cuedPhaseStartMs = now
                    cuedTargetOnsetMs = now
                    hasEma = false
                    ema.fill(0.0)
                    consecutive = 0
                    val text = if (trial.isControl) {
                        "第 ${cuedIndex + 1}/${cuedTrials.size} 次 · 请看向中央十字，不要看闪块"
                    } else {
                        "第 ${cuedIndex + 1}/${cuedTrials.size} 次 · 请注视 $label"
                    }
                    view.setTestMode(
                        true,
                        text,
                        if (trial.isControl) -1 else trial.targetIndex,
                        trial.isControl,
                        true,
                    )
                    if (trial.isControl) {
                        trigger(TriggerLogger.CONTROL_ONSET, "control_onset", trial = cuedIndex + 1)
                    } else {
                        trigger(
                            TriggerLogger.TARGET_ONSET_BASE + trial.targetIndex,
                            "target_onset",
                            trial = cuedIndex + 1,
                            target = label,
                        )
                    }
                }
            }
            1 -> {
                if (!hasEma) {
                    scores.copyInto(ema)
                    hasEma = true
                } else {
                    for (i in ema.indices) ema[i] = ema[i] * EMA_OLD + scores[i] * EMA_NEW
                }
                val top = argmax(ema)
                val second = secondLargest(ema)
                val above = top >= 0 && ema[top] >= threshold && (ema[top] - second) >= margin
                if (above) {
                    consecutive++
                } else {
                    consecutive = 0
                }
                if (above && consecutive >= dynamicRequiredWindows(ema[top] - threshold)) {
                    cuedSelected = top
                    trigger(
                        TriggerLogger.SELECTION,
                        "selection",
                        trial = cuedIndex + 1,
                        target = targetSpecs[top].label,
                    )
                    trigger(
                        TriggerLogger.ACTION_START,
                        "action_start",
                        trial = cuedIndex + 1,
                        target = targetSpecs[top].label,
                    )
                    val actionTrial = cuedIndex + 1
                    val actionTarget = targetSpecs[top].label
                    handler.postDelayed({
                        trigger(TriggerLogger.ACTION_DONE, "action_done", trial = actionTrial, target = actionTarget)
                    }, 900L)
                    view.moveArmTo(top)
                    endCuedTrial(now)
                } else if (now - cuedPhaseStartMs >= CUED_GAZE_MAX_MS) {
                    endCuedTrial(now)
                }
            }
            else -> {
                if (now - cuedPhaseStartMs >= CUED_FEEDBACK_MS) {
                    cuedIndex++
                    beginCuedTrial()
                }
            }
        }
    }

    private fun endCuedTrial(now: Long) {
        val trial = cuedTrials.getOrNull(cuedIndex) ?: return
        val label = if (trial.isControl) "" else targetSpecs[trial.targetIndex].label
        val latency = if (cuedSelected >= 0) now - cuedTargetOnsetMs else -1L
        val outcome = when {
            trial.isControl -> if (cuedSelected >= 0) "false_trigger" else "correct_rejection"
            cuedSelected < 0 -> "miss"
            cuedSelected == trial.targetIndex -> "hit"
            else -> "wrong"
        }
        cuedResults.add(
            CuedResult(
                index = cuedIndex + 1,
                isControl = trial.isControl,
                target = trial.targetIndex,
                selected = cuedSelected,
                outcome = outcome,
                latencyMs = latency,
            ),
        )
        val selectedLabel = targetSpecs.getOrNull(cuedSelected)?.label ?: ""
        val feedback = when (outcome) {
            "hit" -> "✓ 正确 · $label · 响应 %.2fs".format(latency / 1000.0)
            "wrong" -> "✗ 选错：选中 $selectedLabel（目标 $label）"
            "miss" -> "— 未检测到选择（目标 $label）"
            "false_trigger" -> "✗ 误触发：选中 $selectedLabel"
            else -> "✓ 正确未触发"
        }
        trigger(TriggerLogger.TRIAL_END, "trial_end", trial = cuedIndex + 1, target = label)
        cuedPhase = 2
        cuedPhaseStartMs = now
        view.setTestMode(true, feedback, -1, false, false)
        logEvent(
            "CUED_TRIAL",
            JSONObject()
                .put("index", cuedIndex + 1)
                .put("control", trial.isControl)
                .put("target", label)
                .put("selected", selectedLabel)
                .put("outcome", outcome)
                .put("latency_ms", latency),
        )
    }

    private fun finishCuedTest() {
        if (!cuedActive) return
        cuedActive = false
        cuedButton?.text = "提示测试"
        view.setTestMode(false, "", -1, false, false)
        view.resetArm()
        val gaze = cuedResults.filter { !it.isControl }
        val control = cuedResults.filter { it.isControl }
        val hits = gaze.count { it.outcome == "hit" }
        val wrong = gaze.count { it.outcome == "wrong" }
        val miss = gaze.count { it.outcome == "miss" }
        val falseTriggers = control.count { it.outcome == "false_trigger" }
        val controlCorrect = control.count { it.outcome == "correct_rejection" }
        val latencies = gaze.filter { it.outcome == "hit" && it.latencyMs >= 0 }.map { it.latencyMs }.sorted()
        val meanLatency = if (latencies.isNotEmpty()) latencies.average() else 0.0
        val medianLatency = if (latencies.isNotEmpty()) latencies[latencies.size / 2] else 0L
        val accuracy = if (gaze.isNotEmpty()) hits * 100.0 / gaze.size else 0.0
        val falseRate = if (control.isNotEmpty()) falseTriggers * 100.0 / control.size else 0.0
        val summary = JSONObject()
            .put("participant", ExperimentMeta.PARTICIPANT_ID)
            .put("session_id", sessionStamp)
            .put("app_version", ExperimentMeta.APP_VERSION)
            .put("algorithm", algorithm.label)
            .put("threshold", round3(threshold))
            .put("layout", layoutName())
            .put("baseline_p95", round3(lastBaselineP95))
            .put("gaze_trials", gaze.size)
            .put("hits", hits)
            .put("wrong", wrong)
            .put("misses", miss)
            .put("accuracy_percent", round3(accuracy))
            .put("control_trials", control.size)
            .put("false_triggers", falseTriggers)
            .put("correct_rejections", controlCorrect)
            .put("false_rate_percent", round3(falseRate))
            .put("mean_latency_ms", round3(meanLatency))
            .put("median_latency_ms", medianLatency)
            .put("trials", JSONArray().apply {
                cuedResults.forEach { result ->
                    put(
                        JSONObject()
                            .put("index", result.index)
                            .put("control", result.isControl)
                            .put("target", targetSpecs.getOrNull(result.target)?.label ?: "")
                            .put("selected", targetSpecs.getOrNull(result.selected)?.label ?: "")
                            .put("outcome", result.outcome)
                            .put("latency_ms", result.latencyMs),
                    )
                }
            })
        runCatching {
            val dir = File(filesDir, "ssvep_multi").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            File(dir, "cued_${algorithm.label}_$stamp.json").writeText(summary.toString())
        }
        logEvent(
            "CUED_END",
            JSONObject()
                .put("accuracy_percent", round3(accuracy))
                .put("hit", hits)
                .put("wrong", wrong)
                .put("miss", miss)
                .put("false_triggers", falseTriggers)
                .put("correct_rejections", controlCorrect)
                .put("mean_latency_ms", round3(meanLatency))
                .put("median_latency_ms", medianLatency),
        )
        trigger(TriggerLogger.SESSION_END, "session_end", trial = cuedResults.size)
        updateExperimentButtons()
        runCatching {
            AlertDialog.Builder(this)
                .setTitle("提示测试完成（${algorithm.label}）")
                .setMessage(
                    "注视试次：${gaze.size}\n" +
                        "命中：$hits　选错：$wrong　未检测：$miss\n" +
                        "准确率：%.1f%%\n\n".format(accuracy) +
                        "对照试次：${control.size}\n" +
                        "误触发：$falseTriggers　正确未触发：$controlCorrect\n" +
                        "误触率：%.1f%%\n\n".format(falseRate) +
                        "命中响应时间：平均 %.2f s / 中位 %.2f s".format(
                            meanLatency / 1000.0, medianLatency / 1000.0,
                        ),
                )
                .setPositiveButton("确定", null)
                .show()
        }
    }

    private fun abortCuedTest() {
        if (!cuedActive) return
        cuedActive = false
        cuedButton?.text = "提示测试"
        view.setTestMode(false, "", -1, false, false)
        view.resetArm()
        logEvent("CUED_STOP")
        updateExperimentButtons()
    }

    /** 内置合成脑电：8 s 一轮，0–1.2 s 休息，其余时间产生目标频率正弦。 */
    private fun demoChannels(now: Long): Array<DoubleArray> {
        val elapsed = now - demoStartMs
        val cycle = (elapsed / 8_000L).toInt()
        val pos = elapsed % 8_000L
        demoCurrentCycle = cycle
        var target = -1
        if (pos in 1_200L..7_999L && demoSelectedCycle != cycle) {
            // 3D 演示：右→右→上→上→左→下，展示“连续往右，再往上”的累加视角
            val tour = intArrayOf(3, 3, 0, 0, 2, 1)
            target = if (sceneLayout == 3 && !freeLayoutActive) {
                tour[cycle % tour.size]
            } else {
                cycle % targetSpecs.size
            }
        }
        if (cycle != lastDemoCycle) {
            lastDemoCycle = cycle
            lastDemoTarget = -1
        }
        if (target != lastDemoTarget) {
            lastDemoTarget = target
            if (target >= 0) {
                // 只在出现新目标时重置；选中后 target 变 -1 不能让“已选中/搬运中”状态被打断
                hasEma = false
                ema.fill(0.0)
                consecutive = 0
                if (state != MultiTargetSsvepView.STATE_ARMED) {
                    state = MultiTargetSsvepView.STATE_ARMED
                    armed = true
                    selectedIndex = -1
                    view.markArmed()
                    view.clearPreview()
                }
                trigger(
                    TriggerLogger.TARGET_ONSET_BASE + target,
                    "target_onset",
                    trial = trialCount + 1,
                    target = targetSpecs[target].label,
                )
            }
        }
        val n = detector.windowSamples
        val fs = SAMPLE_RATE_HZ
        val baseSec = now / 1000.0
        val targetHz = if (target >= 0) targetSpecs[target].hz else 0.0
        return Array(occipitalSlots.size) { _ ->
            DoubleArray(n) { i ->
                val t = baseSec - WINDOW_SECONDS + i / fs.toDouble()
                val noise = (Math.random() - 0.5) * 2.0
                if (target >= 0) 8.0 * Math.sin(2.0 * Math.PI * targetHz * t) + noise else noise
            }
        }
    }

    private fun evaluate() {
        view.setModeText(currentModeText())
        val n = targetSpecs.size
        val statusText: String
        val channels: Array<DoubleArray>
        if (demoActive) {
            statusText = "connected · demo 合成脑电"
            channels = demoChannels(SystemClock.elapsedRealtime())
        } else {
            val status = liveSource.statusSnapshot(WINDOW_SECONDS)
            statusText = status.sourceStatus
            if (!status.dataAvailable) {
                consecutive = 0
                hasEma = false
                ema.fill(0.0)
                lastStatusText = statusText
                view.renderStatus(statusText, DoubleArray(n), DoubleArray(n), threshold, margin, trialCount)
                logStatus(statusText, DoubleArray(n), DoubleArray(n))
                return
            }
            val window = liveSource.nextWindow(WINDOW_SECONDS)
            if (!window.dataAvailable) {
                consecutive = 0
                lastStatusText = statusText
                view.renderStatus(statusText, DoubleArray(n), DoubleArray(n), threshold, margin, trialCount)
                logStatus(statusText, DoubleArray(n), DoubleArray(n))
                return
            }
            val samples = detector.windowSamples
            channels = Array(occipitalSlots.size) { index ->
                val channel = window.channels.getOrNull(occipitalSlots[index])
                if (channel == null || channel.size < samples) {
                    DoubleArray(samples)
                } else {
                    channel.copyOfRange(channel.size - samples, channel.size)
                }
            }
        }
        lastStatusText = statusText
        val signal = preprocessor.process(channels)
        val artifactP2p = preprocessor.maxPeakToPeak(signal)
        val artifact = artifactP2p > SignalPreprocessor.ARTIFACT_P2P_UV
        val scores = DoubleArray(n)
        for (i in 0 until n) {
            scores[i] = when (algorithm) {
                SsvepAlgorithm.CCA -> detector.score(targetSpecs[i].hz, signal)
                SsvepAlgorithm.FBCCA -> detector.scoreFbcca(targetSpecs[i].hz, signal)
                SsvepAlgorithm.MSI -> detector.scoreMsi(targetSpecs[i].hz, signal)
                SsvepAlgorithm.TRCA -> trcaModel.score(i, signal)
            } ?: 0.0
        }
        if (artifact) {
            // 伪迹窗口：不参与判决/阈值统计，分数置 0 让 EMA 衰减
            scores.fill(0.0)
            artifactCount++
            val nowMs = SystemClock.elapsedRealtime()
            if (nowMs - lastArtifactLogMs > 1000) {
                lastArtifactLogMs = nowMs
                logEvent("ARTIFACT_SKIP", JSONObject().put("p2p_uv", round3(artifactP2p)))
            }
        }
        windowCount++
        lastScores = scores.copyOf()
        if (calibrationActive) {
            handleCalibration(signal, SystemClock.elapsedRealtime(), artifact)
            view.renderStatus(statusText, DoubleArray(n), DoubleArray(n), threshold, margin, trialCount)
            return
        }
        if (baselineActive) {
            handleBaseline(scores, artifact)
            view.renderStatus(statusText, scores, ema, threshold, margin, trialCount)
            logStatus(statusText, scores, ema)
            return
        }
        if (cuedActive) {
            handleCued(scores, SystemClock.elapsedRealtime())
            view.renderStatus(statusText, scores, ema, threshold, margin, cuedIndex + 1)
            logStatus(statusText, scores, ema)
            return
        }
        if (!experimentActive && !controlActive) {
            view.renderStatus(statusText, DoubleArray(n), DoubleArray(n), threshold, margin, trialCount)
            return
        }
        if (!hasEma) {
            scores.copyInto(ema)
            hasEma = true
        } else {
            for (i in 0 until n) ema[i] = ema[i] * EMA_OLD + scores[i] * EMA_NEW
        }
        val now = SystemClock.elapsedRealtime()

        when (state) {
            MultiTargetSsvepView.STATE_SELECTED -> {
                if (now - selectStartMs >= HOLD_MS) {
                    if (controlActive) {
                        trigger(TriggerLogger.TRIAL_END, "trial_end", trial = controlIndex + 1)
                        controlIndex++
                        if (controlIndex >= CONTROL_TRIALS) {
                            finishControlExperiment()
                        } else {
                            beginControlTrial()
                        }
                        return
                    }
                    state = MultiTargetSsvepView.STATE_WAIT_REARM
                    armed = false
                    previewAtMs = 0L
                    view.resetArmed()
                    logEvent(
                        "TRIAL_RESET",
                        JSONObject()
                            .put("trial", trialCount)
                            .put("selected_index", selectedIndex)
                            .put("selected_hz", targetSpecs.getOrNull(selectedIndex)?.hz ?: 0.0),
                    )
                    trigger(
                        TriggerLogger.TRIAL_END,
                        "trial_end",
                        trial = trialCount,
                        target = targetSpecs.getOrNull(selectedIndex)?.label ?: "",
                    )
                }
            }
            MultiTargetSsvepView.STATE_WAIT_REARM -> {
                val decayed = lastSelectedIndex in targetSpecs.indices &&
                    ema[lastSelectedIndex] < threshold
                if (decayed) {
                    state = MultiTargetSsvepView.STATE_ARMED
                    armed = true
                    consecutive = 0
                    selectedIndex = -1
                    previewAtMs = 0L
                    view.markArmed()
                    view.setLatency("")
                    logEvent(
                        "REARM",
                        JSONObject()
                            .put("reason", "decayed")
                            .put("ema", round3(ema.getOrElse(lastSelectedIndex) { 0.0 })),
                    )
                    trigger(TriggerLogger.TRIAL_START, "trial_start", trial = trialCount + 1)
                }
            }
        }

        val top = argmax(ema)
        val second = secondLargest(ema)
        if (controlActive && state != MultiTargetSsvepView.STATE_SELECTED &&
            now - controlTrialStartMs >= CONTROL_TRIAL_MS
        ) {
            logEvent(
                "CONTROL_TRIAL_END",
                JSONObject()
                    .put("index", controlIndex + 1)
                    .put("triggered", controlTrialHadTrigger),
            )
            trigger(TriggerLogger.TRIAL_END, "trial_end", trial = controlIndex + 1)
            controlIndex++
            if (controlIndex >= CONTROL_TRIALS) {
                finishControlExperiment()
            } else {
                beginControlTrial()
            }
            return
        }
        if (state == MultiTargetSsvepView.STATE_ARMED && armed && top >= 0 && !controlActive) {
            if (ema[top] >= PREVIEW_START && (ema[top] - second) >= margin * 0.5) {
                val span = (threshold - PREVIEW_START).coerceAtLeast(0.02)
                val confidence = ((ema[top] - PREVIEW_START) / span).coerceIn(0.0, 1.0)
                view.setPreview(top, confidence)
                if (previewAtMs == 0L) previewAtMs = now
            } else {
                view.clearPreview()
                if (ema[top] < PREVIEW_START * 0.8) previewAtMs = 0L
            }
        } else if (controlActive) {
            view.clearPreview()
        }
        if (state == MultiTargetSsvepView.STATE_ARMED && armed) {
            val useConfidence = experimentActive || demoActive
            val above = top >= 0 && ema[top] >= threshold && (ema[top] - second) >= margin
            if (above && top != candidateIndex) {
                candidateIndex = top
                consecutive = 0
                confirmStreak = 0
            }
            if (above) {
                consecutive++
            } else {
                consecutive = 0
                confirmStreak = 0
                candidateIndex = -1
                if (useConfidence) view.setHintOverride("")
            }
            val required = if (above) dynamicRequiredWindows(ema[top] - threshold) else REQUIRED_CONSECUTIVE
            if (above && consecutive >= required &&
                now - lastSelectAtMs >= REFRACTORY_MS && now >= abstainCooldownUntil
            ) {
                val conf = if (useConfidence) confidenceOf(top, second) else 1.0
                lastConfidence = conf
                var proceed = true
                var confirmed = false
                if (useConfidence) {
                    when {
                        conf < CONF_LOW -> {
                            proceed = false
                            abstainCount++
                            trigger(
                                TriggerLogger.ABSTAIN,
                                "abstain",
                                trial = trialCount + 1,
                                target = targetSpecs[top].label,
                            )
                            logEvent(
                                "ABSTAIN",
                                JSONObject()
                                    .put("target", targetSpecs[top].label)
                                    .put("confidence", round3(conf))
                                    .put("ema", round3(ema[top]))
                                    .put("second_ema", round3(second))
                                    .put("threshold", round3(threshold)),
                            )
                            view.setHintOverride("置信度低（%.0f%%）· 请再试一次".format(conf * 100))
                            abstainCooldownUntil = now + 1000L
                            hasEma = false
                            ema.fill(0.0)
                            consecutive = 0
                            candidateIndex = -1
                            confirmStreak = 0
                            runCatching {
                                Toast.makeText(this, "不确定，请再试一次", Toast.LENGTH_SHORT).show()
                            }
                        }
                        conf < CONF_HIGH -> {
                            confirmStreak++
                            if (confirmStreak < CONFIRM_WINDOWS) {
                                proceed = false
                                view.setHintOverride(
                                    "再确认一次 · 保持注视 %s（置信度 %.0f%%）".format(
                                        targetSpecs[top].label, conf * 100,
                                    ),
                                )
                            } else {
                                confirmed = true
                            }
                        }
                        else -> {
                            confirmStreak = 0
                        }
                    }
                } else {
                    confirmStreak = 0
                }
                if (proceed) {
                view.setHintOverride("")
                selectedIndex = top
                lastSelectedIndex = top
                lastSelectionIndex = top
                lastCorrectedTrial = -1
                correctionButton?.isEnabled = experimentActive
                state = MultiTargetSsvepView.STATE_SELECTED
                selectStartMs = now
                lastSelectAtMs = now
                trialCount++
                if (demoActive) demoSelectedCycle = demoCurrentCycle
                trigger(
                    TriggerLogger.SELECTION,
                    "selection",
                    trial = trialCount,
                    target = targetSpecs[top].label,
                )
                trigger(
                    TriggerLogger.ACTION_START,
                    "action_start",
                    trial = trialCount,
                    target = targetSpecs[top].label,
                )
                val actionTrial = trialCount
                val actionTarget = targetSpecs[top].label
                val actionDelayMs = if (controlActive) 900L else SCENE_ACTION_MS
                handler.postDelayed({
                    if (controlActive) {
                        trigger(TriggerLogger.ACTION_DONE, "action_done", trial = actionTrial, target = actionTarget)
                    } else if (experimentActive &&
                        state == MultiTargetSsvepView.STATE_SELECTED && selectedIndex == top
                    ) {
                        trigger(TriggerLogger.ACTION_DONE, "action_done", trial = actionTrial, target = actionTarget)
                        sceneTaskCount++
                        view.setTaskCount(sceneTaskCount)
                        if (sceneLayout != 3 || freeLayoutActive) {
                            view.setHintOverride("✓ 已搬运 $actionTarget 到收纳区 · 任务完成 $sceneTaskCount")
                        }
                        logEvent(
                            "SCENE_TASK_DONE",
                            JSONObject()
                                .put("trial", actionTrial)
                                .put("target", actionTarget)
                                .put("task_count", sceneTaskCount),
                        )
                    }
                }, actionDelayMs)
                val dynWindows = consecutive
                consecutive = 0
                val dynRequired = dynamicRequiredWindows(ema[top] - threshold)
                val previewLatencyMs = if (previewAtMs > 0L) now - previewAtMs else -1L
                previewAtMs = 0L
                view.clearPreview()
                if (controlActive) {
                    controlTrialHadTrigger = true
                    controlFalseCount++
                    view.setControlMode(
                        true,
                        "误触！第 %d/%d 次 · 已记录（误触率 %.0f%%）".format(
                            controlIndex + 1,
                            CONTROL_TRIALS,
                            controlFalseCount * 100.0 / CONTROL_TRIALS,
                        ),
                    )
                    logEvent(
                        "CONTROL_TRIGGER",
                        JSONObject()
                            .put("index", controlIndex + 1)
                            .put("label", targetSpecs[top].label)
                            .put("score", round3(scores[top]))
                            .put("ema", round3(ema[top]))
                            .put("second_ema", round3(second)),
                    )
                } else {
                    view.setLatency(if (previewLatencyMs > 0) "%.1fs".format(previewLatencyMs / 1000.0) else "")
                    view.showSelected(top)
                    appendLatency(algorithm, previewLatencyMs)
                    beep()
                }
                logEvent(
                    "SELECT",
                    JSONObject()
                        .put("trial", trialCount)
                        .put("index", top)
                        .put("label", targetSpecs[top].label)
                        .put("hz", targetSpecs[top].hz)
                        .put("score", round3(scores[top]))
                        .put("ema", round3(ema[top]))
                        .put("second_ema", round3(second))
                        .put("threshold", round3(threshold))
                        .put("preview_ms", previewLatencyMs)
                        .put("dyn_windows", dynWindows)
                        .put("dyn_required", dynRequired)
                        .put("confidence", round3(conf))
                        .put("confirmed", confirmed)
                        .put("control", controlActive)
                        .put("algorithm", algorithm.label)
                        .put("scores", jsonArray(scores))
                        .put("emas", jsonArray(ema)),
                )
                }
            }
        }

        view.renderStatus(statusText, scores, ema, threshold, margin, trialCount)
        logStatus(statusText, scores, ema)
    }

    private fun argmax(values: DoubleArray): Int {
        var best = -1
        for (i in values.indices) {
            if (best < 0 || values[i] > values[best]) best = i
        }
        return best
    }

    private fun secondLargest(values: DoubleArray): Double {
        var first = Double.NEGATIVE_INFINITY
        var second = Double.NEGATIVE_INFINITY
        for (v in values) {
            if (v > first) {
                second = first
                first = v
            } else if (v > second) {
                second = v
            }
        }
        return if (second.isFinite()) second else 0.0
    }

    private fun logStatus(statusText: String, scores: DoubleArray, emaValues: DoubleArray) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastStatusLogMs < 500L) return
        lastStatusLogMs = now
        logEvent(
            "STATUS",
            JSONObject()
                .put("source", statusText)
                .put("state", state)
                .put("algorithm", algorithm.label)
                .put("threshold", round3(threshold))
                .put("scores", jsonArray(scores))
                .put("emas", jsonArray(emaValues))
                .put("consecutive", consecutive)
                .put("trial_count", trialCount),
        )
    }

    private fun jsonArray(values: DoubleArray): JSONArray {
        val arr = JSONArray()
        for (v in values) arr.put(round3(v))
        return arr
    }

    private fun setupLogger() {
        logDir = File(filesDir, "ssvep_multi").apply { mkdirs() }
        sessionStartWallMs = System.currentTimeMillis()
        sessionStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        triggerLogger = TriggerLogger(logDir, sessionStamp)
        logAlgorithm = algorithm
        logFileFor(algorithm)
    }

    /** 时间戳 trigger：写独立 CSV（和 BDF 对齐用）+ 当前算法的 JSONL。 */
    private fun trigger(code: Int, name: String, trial: Int = -1, target: String = "") {
        val monoNs = System.nanoTime()
        val wallMs = System.currentTimeMillis()
        runCatching {
            triggerLogger.log(code, name, trial, target, algorithm.label, monoNs, wallMs, monoNs)
        }
        logEvent(
            "TRIGGER",
            JSONObject()
                .put("code", code)
                .put("name", name)
                .put("trial", trial)
                .put("target", target)
                .put("t_mono_ns", monoNs)
                .put("t_wall_ms", wallMs)
                .put("t_frame_ns", monoNs)
                .put("algorithm", algorithm.label),
        )
    }

    /** 每个算法一个独立日志文件：multi_<会话>_<算法>.jsonl。 */
    private fun logFileFor(algo: SsvepAlgorithm): File {
        return algorithmLogFiles.getOrPut(algo.name) {
            File(logDir, "multi_${sessionStamp}_${algo.label}.jsonl").also { file ->
                val start = JSONObject()
                    .put("type", "SESSION_START")
                    .put("participant", ExperimentMeta.PARTICIPANT_ID)
                    .put("session_id", sessionStamp)
                    .put("app_version", ExperimentMeta.APP_VERSION)
                    .put("wall_time_ms", System.currentTimeMillis())
                    .put("uptime_ms", SystemClock.elapsedRealtime())
                    .put("profile", settings.profile.displayName)
                    .put("threshold", round3(threshold))
                    .put("margin", round3(margin))
                    .put("window_seconds", WINDOW_SECONDS)
                    .put("required_consecutive", REQUIRED_CONSECUTIVE)
                    .put("hold_ms", HOLD_MS)
                    .put("refractory_ms", REFRACTORY_MS)
                    .put("algorithm", algo.label)
                    .put("layout", layoutName())
                    .put("baseline_p95", round3(lastBaselineP95))
                    .put("demo", demoActive)
                    .put("refresh_rate_hz", displayRefreshRate())
                    .put("targets", JSONArray().apply {
                        targetSpecs.forEach { t ->
                            put(JSONObject().put("label", t.label).put("hz", t.hz))
                        }
                    })
                runCatching { file.appendText(start.toString() + "\n") }
            }
        }
    }

    private fun logEvent(type: String, extra: JSONObject? = null) {
        val json = JSONObject()
            .put("type", type)
            .put("participant", ExperimentMeta.PARTICIPANT_ID)
            .put("session_id", sessionStamp)
            .put("app_version", ExperimentMeta.APP_VERSION)
            .put("wall_time_ms", System.currentTimeMillis())
            .put("uptime_ms", SystemClock.elapsedRealtime())
        if (extra != null) {
            for (key in extra.keys()) json.put(key, extra.get(key))
        }
        runCatching {
            val file = logFileFor(logAlgorithm)
            synchronized(file) { file.appendText(json.toString() + "\n") }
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

    private fun round3(value: Double): Double = (value * 1000.0).roundToInt() / 1000.0

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val SAMPLE_RATE_HZ = 1000
        const val WINDOW_SECONDS = 1.0
        const val WINDOW_SAMPLES = (SAMPLE_RATE_HZ * WINDOW_SECONDS).toInt()
        const val HARMONICS = 3
        const val EVAL_INTERVAL_MS = 50L
        const val REQUIRED_CONSECUTIVE = 4
        const val REFRACTORY_MS = 1_500L
        const val HOLD_MS = 3_000L
        const val SCENE_ACTION_MS = 2_400L
        const val DEFAULT_THRESHOLD = 0.30
        const val DEFAULT_MARGIN = 0.05
        const val EMA_OLD = 0.5
        const val EMA_NEW = 0.5
        const val PREVIEW_START = 0.14
        const val CONTROL_TRIALS = 10
        const val CONTROL_TRIAL_MS = 8_000L
        const val CUED_GAZE_TRIALS = 20
        const val CUED_CONTROL_TRIALS = 10
        const val CUED_PREP_MS = 1_000L
        const val CUED_GAZE_MAX_MS = 4_000L
        const val CUED_FEEDBACK_MS = 800L
        const val CONF_LOW = 0.45
        const val CONF_HIGH = 0.72
        const val CONFIRM_WINDOWS = 12
        const val PREFERENCES = "ssvep_multi"
        const val KEY_THRESHOLD = "multi_threshold"
    }
}
