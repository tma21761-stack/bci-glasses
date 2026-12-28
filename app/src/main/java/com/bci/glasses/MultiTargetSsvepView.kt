package com.bci.glasses

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * 多目标 SSVEP 选择实验视图：
 * - 屏幕上同时显示 4 个不同频率的闪烁块（默认 8.6 / 10 / 12 / 15 Hz，60 Hz 屏幕下的整数帧频率）；
 * - 检测到被试注视某个块（该频率的 CCA 响应最高且超过阈值/余量）后，
 *   其他块渐隐消失，只保留被选中的块；
 * - 保持约 1.5 s 后恢复全部闪块，等待被试移开视线后重新就绪。
 */
class MultiTargetSsvepView(context: Context) : View(context), Choreographer.FrameCallback {

    data class Target(val label: String, val hz: Double)

    companion object {
        const val STATE_ARMED = 0
        const val STATE_SELECTED = 1
        const val STATE_WAIT_REARM = 2
    }

    var targets: List<Target> = listOf(
        Target("8.6 Hz", 60.0 / 7.0),
        Target("10 Hz", 10.0),
        Target("12 Hz", 12.0),
        Target("15 Hz", 15.0),
    )
    var refreshRateHz: Double = 0.0

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(3f)
    }
    private val accentColors = intArrayOf(
        Color.rgb(90, 160, 255), Color.rgb(90, 220, 130),
        Color.rgb(255, 160, 80), Color.rgb(200, 130, 255),
    )
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Color.WHITE
    }
    private val rects = Array(4) { RectF() }
    private var phaseStartNanos = System.nanoTime()
    private var running = false

    private var statusText = "连接中…"
    private var scores = DoubleArray(4)
    private var ema = DoubleArray(4)
    private var threshold = 0.35
    private var margin = 0.04
    private var trialCount = 0
    private var state = STATE_ARMED
    private var selectedIndex = -1
    private var selectionStartNanos = 0L
    private var previewTop = -1
    private var previewConfidence = 0.0
    private var previewSmoothed = 0.0
    private var latencyText = ""
    private var hintOverride = ""
    private var controlMode = false
    private var controlText = ""
    private var calibrationMode = false
    private var calibrationTarget = -1
    private var calibrationText = ""
    private var testMode = false
    private var testCueText = ""
    private var testTarget = -1
    private var testShowCross = false
    private var testFlicker = false
    private var algorithmLabel = "CCA"
    private var sceneEnabled = true
    private var armIndex = -1
    private var armStartNanos = 0L
    private var layoutMode = 3 // 0 = 2×2，1 = 环形，3 = 3D 第一视角（上下左右）
    private val directionNames = arrayOf("上", "下", "左", "右")
    // 3D 第一视角：四个闪块固定在世界坐标的 上/下/左/右；机械臂也固定在场景中，视角转动时两者相对位置不变
    private val blockWorld = arrayOf(
        floatArrayOf(0f, 0.68f, 2.85f),     // 上：8.6 Hz
        floatArrayOf(0f, -0.40f, 2.85f),    // 下：10 Hz
        floatArrayOf(-1.48f, 0.02f, 2.85f), // 左：12 Hz
        floatArrayOf(1.48f, 0.02f, 2.85f),  // 右：15 Hz
    )
    private var viewYaw = 0f
    private var viewPitch = 0f
    private var targetYaw = 0f
    private var targetPitch = 0f
    private val polyPath = Path()
    private var viewWidth = 0
    private var viewHeight = 0
    private var freeLayout = false
    private val freeCenters = Array(4) { i ->
        floatArrayOf(if (i % 2 == 0) 0.25f else 0.75f, if (i < 2) 0.25f else 0.65f)
    }
    private var dragIndex = -1
    private var dragDx = 0f
    private var dragDy = 0f
    private var modeText = "待机"
    private var sceneTaskCount = 0

    fun setRefreshRate(value: Double) {
        refreshRateHz = value
        invalidate()
    }

    fun setAlgorithm(label: String) {
        algorithmLabel = label
        invalidate()
    }

    fun setModeText(text: String) {
        if (modeText == text) return
        modeText = text
        invalidate()
    }

    fun setTaskCount(count: Int) {
        sceneTaskCount = count
        invalidate()
    }

    fun setSceneEnabled(enabled: Boolean) {
        sceneEnabled = enabled
        invalidate()
    }

    /** 机械臂伸向第 index 个目标（抓取动画）；3D 第一视角下改为“视线转向该方向”，机械臂与闪块保持固定相对位置。 */
    fun moveArmTo(index: Int) {
        if (index !in 0 until minOf(targets.size, rects.size)) return
        armIndex = index
        armStartNanos = System.nanoTime()
        if (layoutMode == 3 && !freeLayout) {
            val p = blockWorld[index % blockWorld.size]
            targetYaw = kotlin.math.atan2(p[0].toDouble(), p[2].toDouble()).toFloat() * 0.62f
            targetPitch = kotlin.math.atan2(
                p[1].toDouble(),
                kotlin.math.sqrt(p[0] * p[0] + p[2] * p[2]).toDouble(),
            ).toFloat() * 0.65f
        }
        invalidate()
    }

    fun resetArm() {
        armIndex = -1
        armStartNanos = System.nanoTime()
        // 3D 第一视角：识别后保持当前视角，不自动回到正前方（“不要复位”）
        if (!(layoutMode == 3 && !freeLayout)) {
            targetYaw = 0f
            targetPitch = 0f
        }
        invalidate()
    }

    /** 0 = 2×2，1 = 环形围绕机械臂，3 = 3D 第一视角（上下左右）。 */
    fun setSceneLayout(mode: Int) {
        layoutMode = if (mode == 3) 3 else mode.coerceIn(0, 1)
        if (freeLayout) {
            freeLayout = false
            loadFreeCenters()
        }
        resetArm()
        if (viewWidth > 0 && viewHeight > 0) computeLayout(viewWidth, viewHeight)
        invalidate()
    }

    /** 自由布局：可以拖动 4 个闪块；位置保存到 SharedPreferences。 */
    fun setFreeLayout(enabled: Boolean) {
        freeLayout = enabled
        dragIndex = -1
        loadFreeCenters()
        resetArm()
        if (viewWidth > 0 && viewHeight > 0) computeLayout(viewWidth, viewHeight)
        invalidate()
    }

    private fun loadFreeCenters() {
        val raw = context.getSharedPreferences("ssvep_multi", Context.MODE_PRIVATE)
            .getString("free_layout", null) ?: return
        val parts = raw.split(';')
        if (parts.size != 4) return
        for (i in 0 until 4) {
            val xy = parts[i].split(',')
            if (xy.size == 2) {
                xy[0].toFloatOrNull()?.let { freeCenters[i][0] = it.coerceIn(0.08f, 0.92f) }
                xy[1].toFloatOrNull()?.let { freeCenters[i][1] = it.coerceIn(0.16f, 0.72f) }
            }
        }
    }

    private fun saveFreeCenters() {
        val value = (0 until 4).joinToString(";") { i ->
            "%.4f,%.4f".format(freeCenters[i][0], freeCenters[i][1])
        }
        context.getSharedPreferences("ssvep_multi", Context.MODE_PRIVATE)
            .edit().putString("free_layout", value).apply()
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (!freeLayout) return super.onTouchEvent(event)
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                dragIndex = -1
                for (i in 0 until minOf(targets.size, rects.size)) {
                    if (rects[i].contains(x, y)) {
                        dragIndex = i
                        dragDx = x - rects[i].centerX()
                        dragDy = y - rects[i].centerY()
                        resetArm()
                        break
                    }
                }
                return dragIndex >= 0
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (dragIndex >= 0 && viewWidth > 0 && viewHeight > 0) {
                    val cx = (x - dragDx) / viewWidth
                    val cy = (y - dragDy) / viewHeight
                    freeCenters[dragIndex][0] = cx.coerceIn(0.08f, 0.92f)
                    freeCenters[dragIndex][1] = cy.coerceIn(0.16f, 0.72f)
                    computeLayout(viewWidth, viewHeight)
                    invalidate()
                }
                return dragIndex >= 0
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                if (dragIndex >= 0) {
                    saveFreeCenters()
                    dragIndex = -1
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    fun renderStatus(
        status: String,
        scoreValues: DoubleArray,
        emaValues: DoubleArray,
        thresholdValue: Double,
        marginValue: Double,
        trial: Int,
    ) {
        statusText = status
        scores = scoreValues
        ema = emaValues
        threshold = thresholdValue
        margin = marginValue
        trialCount = trial
        invalidate()
    }

    fun showSelected(index: Int) {
        state = STATE_SELECTED
        selectedIndex = index
        selectionStartNanos = System.nanoTime()
        previewTop = -1
        previewConfidence = 0.0
        hintOverride = ""
        moveArmTo(index)
        invalidate()
    }

    fun resetArmed() {
        state = STATE_WAIT_REARM
        selectedIndex = -1
        previewTop = -1
        previewConfidence = 0.0
        resetArm()
        invalidate()
    }

    fun markArmed() {
        state = STATE_ARMED
        previewTop = -1
        previewConfidence = 0.0
        hintOverride = ""
        resetArm()
        invalidate()
    }

    /** 两阶段反馈：领先频率出现后，其他块按置信度逐渐变淡。 */
    fun setPreview(topIndex: Int, confidence: Double) {
        previewTop = topIndex
        previewConfidence = confidence.coerceIn(0.0, 1.0)
        invalidate()
    }

    fun clearPreview() {
        previewTop = -1
        previewConfidence = 0.0
        invalidate()
    }

    fun setLatency(text: String) {
        latencyText = text
        invalidate()
    }

    /** 临时覆盖底部提示（例如“再确认一次”/“请再试一次”）；传空字符串恢复默认。 */
    fun setHintOverride(text: String) {
        hintOverride = text
        invalidate()
    }

    /** 对照实验模式：显示中央十字和“不要看闪块”提示，闪块保持闪烁以检测误触。 */
    fun setControlMode(active: Boolean, text: String) {
        controlMode = active
        controlText = text
        invalidate()
    }

    /** 校准模式：只让目标块闪烁，其他块静止。 */
    fun setCalibrationMode(active: Boolean, targetIndex: Int, text: String) {
        calibrationMode = active
        calibrationTarget = targetIndex
        calibrationText = text
        invalidate()
    }

    /** 提示式测试模式：cue 文本 + 可选目标高亮/中央十字 + 是否闪烁。 */
    fun setTestMode(
        active: Boolean,
        text: String,
        targetIndex: Int,
        showCross: Boolean,
        flicker: Boolean,
    ) {
        testMode = active
        testCueText = text
        testTarget = targetIndex
        testShowCross = showCross
        testFlicker = flicker
        if (active) {
            state = STATE_ARMED
            selectedIndex = -1
            previewTop = -1
            previewConfidence = 0.0
            previewSmoothed = 0.0
        }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        running = true
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onDetachedFromWindow() {
        running = false
        Choreographer.getInstance().removeFrameCallback(this)
        super.onDetachedFromWindow()
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        previewSmoothed += (previewConfidence - previewSmoothed) * 0.025
        invalidate()
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        viewWidth = w
        viewHeight = h
        computeLayout(w, h)
    }

    private fun computeLayout(w: Int, h: Int) {
        if (freeLayout) {
            val blockW = w * 0.16f
            val blockH = h * 0.21f
            for (i in 0 until 4) {
                val x = freeCenters[i][0] * w
                val y = freeCenters[i][1] * h
                rects[i].set(x - blockW / 2f, y - blockH / 2f, x + blockW / 2f, y + blockH / 2f)
            }
        } else if (layoutMode == 3) {
            update3DLayout(w.toFloat(), h.toFloat())
        } else if (layoutMode == 1) {
            // 环形围绕中央机械臂
            val blockW = w * 0.16f
            val blockH = h * 0.21f
            val cx = w / 2f
            val cy = h * 0.45f
            val rx = w * 0.25f
            val ry = h * 0.20f
            val angles = doubleArrayOf(-140.0, -40.0, 140.0, 40.0)
            for (i in 0 until 4) {
                val angle = Math.toRadians(angles[i])
                val x = cx + cos(angle).toFloat() * rx
                val y = cy + sin(angle).toFloat() * ry
                rects[i].set(x - blockW / 2f, y - blockH / 2f, x + blockW / 2f, y + blockH / 2f)
            }
        } else {
            val blockW = w * 0.17f
            val blockH = h * 0.23f
            val gapX = w * 0.12f
            val gapY = h * 0.11f
            val left = (w - (2f * blockW + gapX)) / 2f
            val top = h * 0.15f
            for (i in 0 until 4) {
                val col = i % 2
                val row = i / 2
                val x = left + col * (blockW + gapX)
                val y = top + row * (blockH + gapY)
                rects[i].set(x, y, x + blockW, y + blockH)
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(10, 16, 24))
        val now = System.nanoTime()
        val w = width.toFloat()
        val h = height.toFloat()

        if (!freeLayout && layoutMode == 3) {
            update3DView(w, h)
            drawBackground3D(canvas, w, h)
        } else {
            drawBackground(canvas, w, h)
        }
        drawFitted(canvas, "SSVEP 机械臂交互", w / 2f, h * 0.055f, w - dp(60f), sp(22f), Color.WHITE)
        val subtitle = if (!freeLayout && layoutMode == 3) {
            "3D 第一视角 · 上/下/左/右对应 4 个闪块 · 算法 $algorithmLabel"
        } else {
            "4 个频率 · 屏幕 ${if (refreshRateHz > 0) "%.0f Hz".format(refreshRateHz) else "?"} · 算法 $algorithmLabel"
        }
        drawFitted(
            canvas,
            subtitle,
            w / 2f, h * 0.098f, w - dp(60f), sp(12f), Color.rgb(150, 200, 190),
        )
        // 模式横幅（左上角）
        if (modeText.isNotEmpty()) {
            textPaint.color = Color.rgb(210, 240, 255)
            textPaint.textSize = sp(12f)
            val tw = textPaint.measureText(modeText)
            val left = dp(18f)
            val top = h * 0.035f
            val bw = tw + dp(26f)
            val bh = dp(28f)
            fillPaint.color = Color.argb(200, 26, 58, 80)
            canvas.drawRoundRect(left, top, left + bw, top + bh, dp(8f), dp(8f), fillPaint)
            strokePaint.color = Color.argb(180, 100, 180, 230)
            strokePaint.strokeWidth = dp(1.5f)
            canvas.drawRoundRect(left, top, left + bw, top + bh, dp(8f), dp(8f), strokePaint)
            drawFitted(canvas, modeText, left + bw / 2f, top + bh * 0.70f, bw - dp(6f), sp(12f), Color.rgb(210, 240, 255))
        }
        if (sceneEnabled && !calibrationMode && !controlMode && sceneTaskCount > 0 && (freeLayout || layoutMode != 3)) {
            drawFitted(
                canvas, "任务完成 $sceneTaskCount", w * 0.88f, h * 0.055f, w * 0.20f, sp(12f),
                Color.rgb(150, 225, 180),
            )
        }

        val hiding = state == STATE_SELECTED
        val fade = if (hiding) {
            ((now - selectionStartNanos) / 800_000_000.0).coerceIn(0.0, 1.0)
        } else {
            0.0
        }
        val previewing = state == STATE_ARMED && previewTop >= 0 && previewSmoothed > 0.01

        if (sceneEnabled && !calibrationMode && !controlMode) {
            if (!freeLayout && layoutMode == 3) drawRobotArm3D(canvas, w, h) else drawRobotArm(canvas, w, h, now)
        }

        for (i in 0 until minOf(targets.size, rects.size)) {
            val selected = state != STATE_ARMED && i == selectedIndex
            val hidden = hiding && !selected
            var alpha = if (hidden) (1.0 - fade).toFloat() else 1f
            if (previewing && i != previewTop) {
                alpha *= (1.0 - 0.95 * previewSmoothed).toFloat()
            }
            if (alpha <= 0.01f) continue
            val rect = rects[i]
            val accent = accentColors[i % accentColors.size]
            // 外发光 + 阴影，让目标像场景中的物体
            fillPaint.color = Color.argb(if (selected) 110 else 45, Color.red(accent), Color.green(accent), Color.blue(accent))
            canvas.drawRoundRect(
                rect.left - dp(12f), rect.top - dp(12f), rect.right + dp(12f), rect.bottom + dp(12f),
                dp(18f), dp(18f), fillPaint,
            )
            fillPaint.color = Color.argb(90, 0, 0, 0)
            canvas.drawRoundRect(
                rect.left + dp(3f), rect.top + dp(6f), rect.right + dp(3f), rect.bottom + dp(6f),
                dp(10f), dp(10f), fillPaint,
            )
            val on = when {
                calibrationMode -> i == calibrationTarget && squareWaveOn(now, targets[i].hz)
                controlMode -> false
                testMode -> testFlicker && squareWaveOn(now, targets[i].hz)
                else -> squareWaveOn(now, targets[i].hz)
            }
            val fillColor = when {
                selected -> Color.rgb(22, 82, 62)
                calibrationMode && i != calibrationTarget -> Color.rgb(20, 26, 30)
                controlMode -> Color.rgb(38, 48, 55)
                testMode && !testFlicker -> Color.rgb(38, 48, 55)
                on -> Color.rgb(245, 248, 245)
                else -> Color.rgb(12, 18, 22)
            }
            fillPaint.color = withAlpha(fillColor, alpha)
            canvas.drawRoundRect(rect, dp(8f), dp(8f), fillPaint)
            strokePaint.color = when {
                selected -> withAlpha(Color.rgb(60, 240, 120), 1f)
                calibrationMode && i == calibrationTarget -> withAlpha(Color.rgb(80, 200, 255), 1f)
                testMode && i == testTarget -> withAlpha(Color.rgb(60, 220, 130), 1f)
                previewing && i == previewTop && previewSmoothed > 0.35 ->
                    withAlpha(Color.rgb(60, 220, 130), 1f)
                else -> withAlpha(accent, alpha * 0.9f)
            }
            strokePaint.strokeWidth = if (selected) dp(6f) else dp(3f)
            canvas.drawRoundRect(rect, dp(8f), dp(8f), strokePaint)

            // 块上方标签
            val labelColor = when {
                selected -> Color.rgb(80, 255, 140)
                testMode && i == testTarget -> Color.rgb(120, 255, 170)
                previewing && i == previewTop && previewSmoothed > 0.35 -> Color.rgb(120, 255, 170)
                else -> withAlpha(Color.rgb(210, 225, 220), alpha)
            }
            val dirPrefix = if (!freeLayout && layoutMode == 3) directionNames[i % directionNames.size] + " · " else ""
            val labelText = when {
                selected -> "已选择 $dirPrefix${targets[i].label}"
                calibrationMode && i == calibrationTarget -> "校准：$dirPrefix${targets[i].label}"
                testMode && i == testTarget -> "目标：$dirPrefix${targets[i].label}"
                previewing && i == previewTop && previewSmoothed > 0.35 -> "领先 $dirPrefix${targets[i].label}"
                else -> "$dirPrefix${targets[i].label}"
            }
            drawFitted(
                canvas, labelText, rect.centerX(), rect.top - dp(10f), rect.width(), sp(14f), labelColor,
            )
            // 块内下方实时评分（画在块内，避免与下一行块的标签重叠）
            val scoreColor = when {
                selected -> Color.rgb(120, 230, 160)
                on -> Color.rgb(55, 65, 70)
                else -> Color.rgb(150, 170, 180)
            }
            if (freeLayout || layoutMode != 3) {
                drawFitted(
                    canvas,
                    "ρ %.2f".format(scores[i]),
                    rect.centerX(), rect.bottom - dp(10f), rect.width() - dp(16f), sp(12f),
                    withAlpha(scoreColor, if (hidden) alpha else 1f),
                )
            }
        }

        // 四频率实时评分条（阈值线 + 当前评分）；3D 沉浸场景只保留四个方向
        if (freeLayout || layoutMode != 3) run {
            val barW = w * 0.16f
            val barH = dp(8f)
            val gap = w * 0.025f
            val totalW = 4 * barW + 3 * gap
            var bx = (w - totalW) / 2f
            val by = h * 0.775f
            val scale = 0.60f
            val freqColors = intArrayOf(
                Color.rgb(90, 160, 255), Color.rgb(90, 220, 130),
                Color.rgb(255, 160, 80), Color.rgb(200, 130, 255),
            )
            for (i in 0 until minOf(4, scores.size)) {
                fillPaint.color = Color.rgb(28, 36, 42)
                canvas.drawRoundRect(bx, by, bx + barW, by + barH, dp(3f), dp(3f), fillPaint)
                val fraction = (scores[i] / scale).toFloat().coerceIn(0f, 1f)
                fillPaint.color = freqColors[i]
                canvas.drawRoundRect(bx, by, bx + barW * fraction, by + barH, dp(3f), dp(3f), fillPaint)
                // 阈值刻度
                strokePaint.color = Color.rgb(255, 120, 90)
                strokePaint.strokeWidth = dp(2f)
                val tickX = bx + barW * (threshold / scale).toFloat().coerceIn(0f, 1f)
                canvas.drawLine(tickX, by - dp(2f), tickX, by + barH + dp(2f), strokePaint)
                drawFitted(
                    canvas, targets.getOrNull(i)?.label ?: "", bx + barW / 2f, by - dp(5f),
                    barW, sp(10f), Color.rgb(180, 200, 205),
                )
                bx += barW + gap
            }
        }

        // 对照实验/提示测试：中央十字
        if (controlMode || (testMode && testShowCross)) {
            strokePaint.color = Color.rgb(230, 240, 235)
            strokePaint.strokeWidth = dp(3f)
            val cx = w / 2f
            val cy = h * 0.48f
            val cross = dp(22f)
            canvas.drawLine(cx - cross, cy, cx + cross, cy, strokePaint)
            canvas.drawLine(cx, cy - cross, cx, cy + cross, strokePaint)
        }

        // 底部状态（3D 沉浸场景隐藏调试数字，只保留四个方向 + 机械臂）
        if (freeLayout || layoutMode != 3) {
            val statusColor = when {
                statusText.startsWith("connected") -> Color.rgb(120, 230, 160)
                statusText.contains("buffering") -> Color.rgb(240, 210, 100)
                else -> Color.rgb(240, 150, 120)
            }
            drawFitted(canvas, statusText, w / 2f, h * 0.83f, w - dp(40f), sp(12f), statusColor)
            drawFitted(
                canvas,
                "阈值 %.2f　　余量 %.2f　　试次 %d".format(threshold, margin, trialCount),
                w / 2f, h * 0.868f, w - dp(40f), sp(15f), Color.WHITE,
            )
        }

        val hint = when (state) {
            STATE_SELECTED -> "已选择 ${targets.getOrNull(selectedIndex)?.label ?: ""} · 其他闪块已隐藏（3 s 后恢复）"
            STATE_WAIT_REARM -> "闪块已恢复：请先移开视线，待评分回落后重新就绪"
            else -> if (layoutMode == 3 && !freeLayout) {
                "注视 上/下/左/右 闪块 → 第一视角转向该方向"
            } else if (freeLayout) {
                "拖动闪块调整位置 · 点开始实验后机械臂抓取"
            } else {
                "注视一个闪块 → 机械臂抓取它，其他闪块消失"
            }
        }
        val hintWithLatency = if (latencyText.isNotEmpty()) "$hint · 本次响应 $latencyText" else hint
        val shownHint = if (hintOverride.isNotEmpty()) hintOverride else hintWithLatency
        if (controlMode) {
            drawFitted(canvas, controlText, w / 2f, h * 0.905f, w - dp(32f), sp(15f), Color.rgb(255, 210, 130))
        } else if (testMode) {
            drawFitted(canvas, testCueText, w / 2f, h * 0.905f, w - dp(32f), sp(16f), Color.rgb(255, 225, 150))
        } else if (calibrationMode) {
            drawFitted(canvas, calibrationText, w / 2f, h * 0.905f, w - dp(32f), sp(15f), Color.rgb(140, 210, 255))
        } else {
            drawFitted(canvas, shownHint, w / 2f, h * 0.905f, w - dp(32f), sp(13f), Color.rgb(150, 175, 185))
        }
    }

    /** 场景背景：深色渐变 + 中央光晕 + 星点 + 桌面。 */
    private fun drawBackground(canvas: Canvas, w: Float, h: Float) {
        bgPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(Color.rgb(12, 18, 38), Color.rgb(6, 10, 22), Color.rgb(2, 3, 8)),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        bgPaint.shader = RadialGradient(
            w / 2f, h * 0.47f, h * 0.62f,
            intArrayOf(Color.argb(95, 55, 95, 170), Color.argb(40, 30, 55, 100), Color.TRANSPARENT),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(w / 2f, h * 0.47f, h * 0.62f, bgPaint)
        bgPaint.shader = null
        // 星点
        for (i in 0 until 54) {
            val x = ((i * 197 + 31) % 997) / 997f * w
            val y = ((i * 89 + 17) % 991) / 991f * h * 0.80f
            val alpha = 22 + (i * 13) % 38
            bgPaint.color = Color.argb(alpha, 190, 215, 255)
            canvas.drawCircle(x, y, dp(1.1f + (i % 3) * 0.5f), bgPaint)
        }
        // 桌面
        bgPaint.color = Color.argb(70, 35, 55, 90)
        canvas.drawOval(w * 0.16f, h * 0.66f, w * 0.84f, h * 1.02f, bgPaint)
        bgPaint.color = Color.argb(45, 90, 130, 190)
        canvas.drawOval(w * 0.22f, h * 0.70f, w * 0.78f, h * 0.98f, bgPaint)
    }

    // ================= 3D 第一视角（上/下/左/右） =================

    private fun project3D(x: Float, y: Float, z: Float, w: Float, h: Float): FloatArray {
        val f = minOf(w, h) * 0.92f
        val cy = kotlin.math.cos(viewYaw)
        val sy = kotlin.math.sin(viewYaw)
        val x1 = x * cy - z * sy
        val z1 = x * sy + z * cy
        val cp = kotlin.math.cos(viewPitch)
        val sp = kotlin.math.sin(viewPitch)
        val y1 = y * cp - z1 * sp
        val z2 = y * sp + z1 * cp
        if (z2 < 0.15f) return floatArrayOf(-9999f, -9999f, 0f)
        return floatArrayOf(
            w / 2f + f * x1 / z2,
            h * 0.48f - f * y1 / z2,
            z2,
        )
    }

    private fun update3DView(w: Float, h: Float) {
        viewYaw += (targetYaw - viewYaw) * 0.18f
        viewPitch += (targetPitch - viewPitch) * 0.18f
        update3DLayout(w, h)
    }

    private fun update3DLayout(w: Float, h: Float) {
        val f = minOf(w, h) * 0.92f
        for (i in 0 until 4) {
            val p = blockWorld[i % blockWorld.size]
            val q = project3D(p[0], p[1], p[2], w, h)
            val z = q[2].coerceAtLeast(0.4f)
            val bw = f * 1.05f / z
            val bh = f * 0.62f / z
            rects[i].set(q[0] - bw / 2f, q[1] - bh / 2f, q[0] + bw / 2f, q[1] + bh / 2f)
        }
    }

    private fun drawBackground3D(canvas: Canvas, w: Float, h: Float) {
        bgPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(Color.rgb(4, 7, 14), Color.rgb(8, 14, 26), Color.rgb(2, 3, 7)),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        bgPaint.shader = null

        val floorY = -0.95f
        val ceilY = 1.35f
        val wallX = 3.3f
        val backZ = 6.6f
        val nearZ = 0.65f

        fun q(x: Float, y: Float, z: Float): FloatArray = project3D(x, y, z, w, h)
        fun poly(pts: List<FloatArray>, color: Int) {
            if (pts.any { it[2] <= 0f }) return
            polyPath.reset()
            polyPath.moveTo(pts[0][0], pts[0][1])
            for (i in 1 until pts.size) polyPath.lineTo(pts[i][0], pts[i][1])
            polyPath.close()
            fillPaint.color = color
            canvas.drawPath(polyPath, fillPaint)
        }
        fun line(a: FloatArray, b: FloatArray, color: Int, width: Float) {
            if (a[2] <= 0f || b[2] <= 0f) return
            strokePaint.color = color
            strokePaint.strokeWidth = width
            canvas.drawLine(a[0], a[1], b[0], b[1], strokePaint)
        }
        fun box(cx: Float, cy: Float, cz: Float, sx: Float, sy: Float, sz: Float, side: Int, top: Int, edge: Int) {
            val x0 = cx - sx / 2f; val x1 = cx + sx / 2f
            val y0 = cy - sy / 2f; val y1 = cy + sy / 2f
            val z0 = cz - sz / 2f; val z1 = cz + sz / 2f
            val fbl = q(x0, y0, z0); val fbr = q(x1, y0, z0); val ftr = q(x1, y1, z0); val ftl = q(x0, y1, z0)
            val bbl = q(x0, y0, z1); val bbr = q(x1, y0, z1); val btr = q(x1, y1, z1); val btl = q(x0, y1, z1)
            poly(listOf(fbl, fbr, ftr, ftl), side)
            poly(listOf(fbr, bbr, btr, ftr), Color.rgb(22, 34, 48))
            poly(listOf(fbl, bbl, btl, ftl), Color.rgb(18, 28, 40))
            poly(listOf(ftl, ftr, btr, btl), top)
            line(fbl, fbr, edge, dp(1.2f)); line(fbr, ftr, edge, dp(1.2f)); line(ftr, ftl, edge, dp(1.2f)); line(ftl, fbl, edge, dp(1.2f))
            line(ftl, btl, edge, dp(1f)); line(ftr, btr, edge, dp(1f)); line(fbr, bbr, edge, dp(1f))
        }

        // 天花板 / 后墙 / 侧墙 / 地板（固定在世界坐标，随第一视角一起变换）
        poly(listOf(q(-wallX, ceilY, nearZ), q(wallX, ceilY, nearZ), q(wallX, ceilY, backZ), q(-wallX, ceilY, backZ)), Color.rgb(7, 12, 22))
        poly(listOf(q(-wallX, ceilY, backZ), q(wallX, ceilY, backZ), q(wallX, floorY, backZ), q(-wallX, floorY, backZ)), Color.rgb(12, 22, 38))
        poly(listOf(q(-wallX, ceilY, nearZ), q(-wallX, ceilY, backZ), q(-wallX, floorY, backZ), q(-wallX, floorY, nearZ)), Color.rgb(9, 16, 28))
        poly(listOf(q(wallX, ceilY, nearZ), q(wallX, ceilY, backZ), q(wallX, floorY, backZ), q(wallX, floorY, nearZ)), Color.rgb(9, 16, 28))
        poly(listOf(q(-wallX, floorY, nearZ), q(wallX, floorY, nearZ), q(wallX, floorY, backZ), q(-wallX, floorY, backZ)), Color.rgb(8, 12, 20))

        // 侧墙面板线 + 灯带
        for (y in listOf(-0.55f, 0.2f, 0.85f)) {
            line(q(-wallX, y, nearZ + 0.4f), q(-wallX, y, backZ), Color.argb(45, 120, 170, 210), dp(1.2f))
            line(q(wallX, y, nearZ + 0.4f), q(wallX, y, backZ), Color.argb(45, 120, 170, 210), dp(1.2f))
        }
        for (z in listOf(1.6f, 3.0f, 4.4f, 5.8f)) {
            line(q(-wallX, floorY, z), q(-wallX, ceilY, z), Color.argb(40, 110, 160, 205), dp(1f))
            line(q(wallX, floorY, z), q(wallX, ceilY, z), Color.argb(40, 110, 160, 205), dp(1f))
        }
        line(q(-wallX, 0.55f, 1.2f), q(-wallX, 0.55f, 5.9f), Color.argb(150, 80, 180, 255), dp(3f))
        line(q(wallX, 0.55f, 1.2f), q(wallX, 0.55f, 5.9f), Color.argb(150, 80, 180, 255), dp(3f))

        // 后墙：大窗/门框 + 面板网格
        val zf = backZ - 0.02f
        poly(listOf(q(-1.55f, -0.62f, zf), q(1.55f, -0.62f, zf), q(1.55f, 0.85f, zf), q(-1.55f, 0.85f, zf)), Color.rgb(18, 38, 62))
        poly(listOf(q(-1.38f, -0.46f, zf - 0.01f), q(1.38f, -0.46f, zf - 0.01f), q(1.38f, 0.69f, zf - 0.01f), q(-1.38f, 0.69f, zf - 0.01f)), Color.rgb(28, 62, 98))
        for (x in listOf(-1.55f, 1.55f)) {
            line(q(x, -0.62f, zf), q(x, 0.85f, zf), Color.argb(210, 100, 200, 255), dp(3f))
        }
        line(q(-1.55f, 0.85f, zf), q(1.55f, 0.85f, zf), Color.argb(210, 100, 200, 255), dp(3f))
        line(q(-1.55f, -0.62f, zf), q(1.55f, -0.62f, zf), Color.argb(160, 100, 200, 255), dp(3f))
        for (x in listOf(-0.45f, 0.45f)) line(q(x, -0.46f, zf), q(x, 0.69f, zf), Color.argb(140, 140, 210, 255), dp(2f))
        line(q(-1.38f, 0.2f, zf), q(1.38f, 0.2f, zf), Color.argb(120, 140, 210, 255), dp(2f))
        // 墙面网格
        for (x in listOf(-2.6f, -2.0f, 2.0f, 2.6f)) line(q(x, -0.95f, zf), q(x, 1.35f, zf), Color.argb(34, 110, 160, 200), dp(1f))
        for (y in listOf(-0.35f, 0.35f, 1.0f)) line(q(-wallX, y, zf), q(wallX, y, zf), Color.argb(34, 110, 160, 200), dp(1f))

        // 天花板灯带（只放靠后位置，避免近处透视被拉成巨大光带）
        for (lx in listOf(-1.45f, 0f, 1.45f)) {
            val z0 = 4.4f; val z1 = 6.2f
            poly(listOf(q(lx - 0.07f, ceilY - 0.03f, z0), q(lx + 0.07f, ceilY - 0.03f, z0), q(lx + 0.07f, ceilY - 0.03f, z1), q(lx - 0.07f, ceilY - 0.03f, z1)), Color.argb(190, 150, 205, 255))
            line(q(lx, ceilY - 0.04f, z0), q(lx, ceilY - 0.04f, z1), Color.argb(30, 150, 205, 255), dp(6f))
        }

        // 地板透视网格 + 地砖
        for (gx in -3..3) {
            val a = q(gx.toFloat(), floorY + 0.01f, 0.9f); val b = q(gx.toFloat(), floorY + 0.01f, 6.5f)
            line(a, b, Color.argb(38, 100, 150, 195), dp(1.2f))
        }
        for (gz in 1..7) {
            val a = q(-wallX, floorY + 0.01f, gz.toFloat()); val b = q(wallX, floorY + 0.01f, gz.toFloat())
            line(a, b, Color.argb(34, 100, 150, 195), dp(1.2f))
        }
        // 机械臂底座平台
        val c1 = q(-0.95f, floorY + 0.015f, 1.7f); val c2 = q(0.95f, floorY + 0.015f, 1.7f)
        val c3 = q(0f, floorY + 0.015f, 0.75f); val c4 = q(0f, floorY + 0.015f, 2.65f)
        if (c1[2] > 0f && c2[2] > 0f && c3[2] > 0f && c4[2] > 0f) {
            fillPaint.color = Color.argb(150, 16, 30, 46)
            canvas.drawOval(minOf(c1[0], c2[0]), c3[1], maxOf(c1[0], c2[0]), c4[1], fillPaint)
            strokePaint.color = Color.argb(150, 90, 180, 235)
            strokePaint.strokeWidth = dp(2f)
            canvas.drawOval(minOf(c1[0], c2[0]), c3[1], maxOf(c1[0], c2[0]), c4[1], strokePaint)
        }

        // 背景道具：两侧堆放的箱子（给场景纵深）
        box(-2.35f, floorY + 0.28f, 4.65f, 0.92f, 0.56f, 0.72f, Color.rgb(26, 42, 58), Color.rgb(38, 58, 78), Color.argb(160, 90, 130, 160))
        box(-2.30f, floorY + 0.70f, 4.60f, 0.56f, 0.28f, 0.52f, Color.rgb(30, 46, 62), Color.rgb(42, 62, 82), Color.argb(150, 90, 130, 160))
        box(2.30f, floorY + 0.30f, 4.85f, 1.0f, 0.60f, 0.72f, Color.rgb(28, 42, 58), Color.rgb(40, 58, 78), Color.argb(160, 90, 130, 160))
        box(2.26f, floorY + 0.74f, 4.80f, 0.62f, 0.28f, 0.52f, Color.rgb(32, 46, 62), Color.rgb(44, 62, 82), Color.argb(150, 90, 130, 160))
    }

    /** 第一视角机械臂：固定在世界坐标，不随风块选择单独移动；视角转动时与闪块一起变换。 */
    private fun drawRobotArm3D(canvas: Canvas, w: Float, h: Float) {
        val base = project3D(0f, -0.70f, 1.7f, w, h)
        val elbow = project3D(0.65f, -0.38f, 1.9f, w, h)
        val wrist = project3D(0.38f, -0.16f, 2.2f, w, h)
        val tip = project3D(0.32f, 0.08f, 2.5f, w, h)
        if (base[2] <= 0f || elbow[2] <= 0f || wrist[2] <= 0f) return
        val bScale = (2.0f / base[2]).coerceIn(0.6f, 1.8f)
        // 底座
        fillPaint.color = Color.argb(110, 0, 0, 0)
        canvas.drawOval(base[0] - dp(44f) * bScale, base[1] - dp(8f) * bScale, base[0] + dp(44f) * bScale, base[1] + dp(18f) * bScale, fillPaint)
        fillPaint.color = Color.rgb(60, 95, 125)
        canvas.drawCircle(base[0], base[1], dp(17f) * bScale, fillPaint)
        fillPaint.color = Color.rgb(25, 38, 50)
        canvas.drawCircle(base[0], base[1], dp(8f) * bScale, fillPaint)
        // 连杆
        strokePaint.color = Color.rgb(120, 180, 225)
        strokePaint.strokeWidth = dp(10f) * bScale
        canvas.drawLine(base[0], base[1], elbow[0], elbow[1], strokePaint)
        strokePaint.color = Color.rgb(90, 150, 200)
        canvas.drawLine(elbow[0], elbow[1], wrist[0], wrist[1], strokePaint)
        // 关节
        fillPaint.color = Color.rgb(185, 215, 238)
        canvas.drawCircle(elbow[0], elbow[1], dp(8f) * bScale, fillPaint)
        canvas.drawCircle(wrist[0], wrist[1], dp(7f) * bScale, fillPaint)
        // 夹爪
        strokePaint.color = Color.rgb(225, 238, 248)
        strokePaint.strokeWidth = dp(4.5f) * bScale
        for (sign in listOf(-1f, 1f)) {
            val sx = wrist[0] + sign * dp(9f) * bScale
            val ex = tip[0] + sign * dp(13f) * bScale
            canvas.drawLine(sx, wrist[1], ex, tip[1], strokePaint)
        }
    }

    /** 2D 机械臂：底座在 4 个目标中央；选中后 伸向目标→夹取→搬到收纳区→返回。 */
    private fun drawRobotArm(canvas: Canvas, w: Float, h: Float, now: Long) {
        val baseX = w / 2f
        val baseY = h * 0.47f
        val homeX = baseX
        val homeY = baseY - h * 0.17f
        val boxX = w * 0.89f
        val boxY = h * 0.62f
        val moving = armIndex in 0 until minOf(targets.size, rects.size)
        val elapsedMs = if (moving) (now - armStartNanos) / 1_000_000.0 else 0.0
        fun ease(p: Double): Float {
            val x = p.coerceIn(0.0, 1.0)
            return (x * x * (3.0 - 2.0 * x)).toFloat()
        }
        var targetX = homeX
        var targetY = homeY
        var objectAlpha = 0f
        if (moving) {
            val rect = rects[armIndex]
            val tx = rect.centerX()
            val ty = rect.centerY()
            when {
                elapsedMs < 900.0 -> {
                    targetX = homeX + (tx - homeX) * ease(elapsedMs / 900.0)
                    targetY = homeY + (ty - homeY) * ease(elapsedMs / 900.0)
                }
                elapsedMs < 1_200.0 -> {
                    targetX = tx
                    targetY = ty
                }
                elapsedMs < 2_100.0 -> {
                    val p = ease((elapsedMs - 1_200.0) / 900.0)
                    targetX = tx + (boxX - tx) * p
                    targetY = ty + (boxY - ty) * p
                }
                elapsedMs < 2_400.0 -> {
                    targetX = boxX
                    targetY = boxY
                    objectAlpha = ((2_400.0 - elapsedMs) / 300.0).toFloat().coerceIn(0f, 1f)
                }
                else -> {
                    val p = ease((elapsedMs - 2_400.0) / 600.0)
                    targetX = boxX + (homeX - boxX) * p
                    targetY = boxY + (homeY - boxY) * p
                }
            }
            if (elapsedMs in 900.0..2_100.0) objectAlpha = 1f
        }
        val accent = accentColors[(if (armIndex >= 0) armIndex else 0) % accentColors.size]

        // 收纳区
        val active = objectAlpha > 0.05f && (targetX > w * 0.80f)
        fillPaint.color = if (active) withAlpha(accent, 0.35f) else Color.argb(150, 30, 50, 70)
        canvas.drawRoundRect(boxX - dp(48f), boxY - dp(28f), boxX + dp(48f), boxY + dp(28f), dp(10f), dp(10f), fillPaint)
        strokePaint.color = if (active) withAlpha(accent, 1f) else Color.argb(170, 120, 170, 210)
        strokePaint.strokeWidth = dp(2.5f)
        canvas.drawRoundRect(boxX - dp(48f), boxY - dp(28f), boxX + dp(48f), boxY + dp(28f), dp(10f), dp(10f), strokePaint)
        drawFitted(canvas, "收纳区", boxX, boxY + dp(5f), dp(70f), sp(11f), Color.rgb(190, 220, 240))

        val reachDist = kotlin.math.sqrt(
            (targetX - baseX) * (targetX - baseX) + (targetY - baseY) * (targetY - baseY),
        )
        // 自由布局时目标可能较远，连杆自动加长以够到目标
        val l1 = maxOf(h * 0.25f, (reachDist + dp(24f)) / 2f)
        val l2 = l1
        // 两连杆逆运动学
        var dx = targetX - baseX
        var dy = targetY - baseY
        var dist = kotlin.math.sqrt(dx * dx + dy * dy)
        val minDist = kotlin.math.abs(l1 - l2) + dp(6f)
        val maxDist = l1 + l2 - dp(6f)
        if (dist < 1e-3f) {
            dx = 0f
            dy = -1f
            dist = 1f
        }
        dist = dist.coerceIn(minDist, maxDist)
        val ux = dx / kotlin.math.sqrt(dx * dx + dy * dy)
        val uy = dy / kotlin.math.sqrt(dx * dx + dy * dy)
        val a = (l1 * l1 - l2 * l2 + dist * dist) / (2f * dist)
        val hgt = kotlin.math.sqrt((l1 * l1 - a * a).coerceAtLeast(0f))
        // 选一个让肘部略微朝上的解
        val ex = baseX + a * ux - hgt * uy
        val ey = baseY + a * uy + hgt * ux
        val wx = baseX + dist * ux
        val wy = baseY + dist * uy

        // 底座
        fillPaint.color = Color.argb(120, 0, 0, 0)
        canvas.drawOval(baseX - dp(42f), baseY + dp(8f), baseX + dp(42f), baseY + dp(34f), fillPaint)
        fillPaint.color = Color.rgb(70, 110, 140)
        canvas.drawCircle(baseX, baseY, dp(18f), fillPaint)
        fillPaint.color = Color.rgb(30, 45, 58)
        canvas.drawCircle(baseX, baseY, dp(9f), fillPaint)
        // 连杆
        strokePaint.color = Color.rgb(130, 190, 235)
        strokePaint.strokeWidth = dp(11f)
        canvas.drawLine(baseX, baseY, ex, ey, strokePaint)
        strokePaint.color = Color.rgb(100, 160, 210)
        canvas.drawLine(ex, ey, wx, wy, strokePaint)
        // 关节
        fillPaint.color = Color.rgb(190, 220, 240)
        canvas.drawCircle(ex, ey, dp(8f), fillPaint)
        canvas.drawCircle(wx, wy, dp(7f), fillPaint)
        // 夹爪
        val angle = kotlin.math.atan2((wy - ey).toDouble(), (wx - ex).toDouble())
        val clawLen = dp(16f)
        val spread = dp(10f)
        strokePaint.strokeWidth = dp(5f)
        strokePaint.color = Color.rgb(230, 240, 250)
        for (sign in listOf(-1f, 1f)) {
            val ca = angle + sign * 0.45
            val sx = wx + kotlin.math.cos(ca).toFloat() * spread
            val sy = wy + kotlin.math.sin(ca).toFloat() * spread
            val gx = wx + kotlin.math.cos(ca).toFloat() * (spread + clawLen)
            val gy = wy + kotlin.math.sin(ca).toFloat() * (spread + clawLen)
            canvas.drawLine(sx, sy, gx, gy, strokePaint)
        }
        // 夹在夹爪里的小物体
        if (objectAlpha > 0.05f) {
            val size = dp(13f)
            fillPaint.color = withAlpha(accent, objectAlpha)
            canvas.drawRoundRect(wx - size, wy - size, wx + size, wy + size, dp(4f), dp(4f), fillPaint)
            strokePaint.color = withAlpha(Color.rgb(250, 250, 250), objectAlpha)
            strokePaint.strokeWidth = dp(2f)
            canvas.drawRoundRect(wx - size, wy - size, wx + size, wy + size, dp(4f), dp(4f), strokePaint)
        }
        // 标签
        drawFitted(
            canvas, "机械臂", baseX, baseY + dp(34f), dp(80f), sp(11f), Color.rgb(160, 200, 220),
        )
    }

    private fun squareWaveOn(nowNanos: Long, frequencyHz: Double): Boolean {
        val elapsedSeconds = (nowNanos - phaseStartNanos) / 1_000_000_000.0
        val cycles = elapsedSeconds * frequencyHz
        return cycles - floor(cycles) < 0.5
    }

    private fun withAlpha(color: Int, alpha: Float): Int {
        val a = (Color.alpha(color) * alpha).toInt().coerceIn(0, 255)
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun drawFitted(
        canvas: Canvas, value: String, x: Float, y: Float, maxWidth: Float, size: Float, color: Int,
    ) {
        textPaint.color = color
        textPaint.textSize = size
        while (textPaint.measureText(value) > maxWidth && textPaint.textSize > sp(8f)) {
            textPaint.textSize -= sp(0.5f)
        }
        canvas.drawText(value, x, y, textPaint)
    }

    private fun dp(value: Float) = value * resources.displayMetrics.density
    private fun sp(value: Float) = value * resources.displayMetrics.scaledDensity
}
