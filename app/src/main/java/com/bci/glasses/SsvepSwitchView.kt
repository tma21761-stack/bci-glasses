package com.bci.glasses

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import kotlin.math.floor

/**
 * 单目标 SSVEP 触发模式的绘制视图：
 * - 中央一个 10 Hz 方波闪烁块（50% 占空比）
 * - 顶部标题、底部状态/评分/阈值/触发计数
 * - 触发时绿色边框 + 大字提示
 * - 校准时显示分阶段提示
 */
class SsvepSwitchView(context: Context) : View(context), Choreographer.FrameCallback {

    var frequencyHz: Double = 10.0
    var refreshRateHz: Double = 0.0

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(4f)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Color.WHITE
    }
    private val target = RectF()
    private var phaseStartNanos = System.nanoTime()

    private var flickerEnabled = true
    private var statusText = "连接中…"
    private var score: Double? = null
    private var scoreEma: Double? = null
    private var threshold = 0.40
    private var consecutive = 0
    private var requiredConsecutive = 5
    private var triggerCount = 0
    private var triggerFlashUntilNanos = 0L
    private var calibrationText: String? = null
    private var running = false

    fun setFlickerEnabled(enabled: Boolean) {
        flickerEnabled = enabled
        invalidate()
    }

    fun setRefreshRate(value: Double) {
        refreshRateHz = value
        invalidate()
    }

    fun resetPhase() {
        phaseStartNanos = System.nanoTime()
        invalidate()
    }

    fun update(
        status: String,
        score: Double?,
        scoreEma: Double?,
        threshold: Double,
        consecutive: Int,
        requiredConsecutive: Int,
        triggerCount: Int,
    ) {
        this.statusText = status
        this.score = score
        this.scoreEma = scoreEma
        this.threshold = threshold
        this.consecutive = consecutive
        this.requiredConsecutive = requiredConsecutive
        this.triggerCount = triggerCount
        invalidate()
    }

    fun flashTrigger(count: Int) {
        triggerCount = count
        triggerFlashUntilNanos = System.nanoTime() + 900_000_000L
        invalidate()
    }

    fun setCalibrationText(text: String?) {
        calibrationText = text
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
        invalidate()
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val side = (minOf(w.toFloat() * 0.42f, h.toFloat() * 0.42f)).coerceAtLeast(dp(150f))
        val centerX = w / 2f
        val centerY = h * 0.38f
        target.set(centerX - side / 2f, centerY - side / 2f, centerX + side / 2f, centerY + side / 2f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(10, 16, 24))
        val now = System.nanoTime()

        // 闪烁块：10 Hz 方波，50% 占空比
        val on = flickerEnabled && squareWaveOn(now)
        fillPaint.color = if (!flickerEnabled) {
            Color.rgb(38, 52, 60)
        } else if (on) {
            Color.rgb(245, 248, 245)
        } else {
            Color.rgb(12, 18, 20)
        }
        canvas.drawRoundRect(target, dp(8f), dp(8f), fillPaint)
        strokePaint.color = Color.rgb(70, 90, 100)
        canvas.drawRoundRect(target, dp(8f), dp(8f), strokePaint)

        // 顶部标题
        drawFitted(canvas, "单目标 SSVEP 触发", width / 2f, dp(48f), width - dp(48f), sp(24f), Color.WHITE)
        drawFitted(
            canvas,
            "闪块 ${frequencyHz.toInt()} Hz · 屏幕 ${if (refreshRateHz > 0) "%.0f Hz".format(refreshRateHz) else "?"}",
            width / 2f, dp(84f), width - dp(48f), sp(14f), Color.rgb(150, 200, 190),
        )

        // 触发闪烁提示
        if (now < triggerFlashUntilNanos) {
            strokePaint.color = Color.rgb(60, 240, 120)
            strokePaint.strokeWidth = dp(10f)
            canvas.drawRect(target, strokePaint)
            strokePaint.strokeWidth = dp(4f)
            drawFitted(
                canvas, "★ 已触发 #$triggerCount ★",
                width / 2f, target.top - dp(24f), width - dp(48f), sp(30f), Color.rgb(90, 255, 140),
            )
        }

        // 状态行
        val statusColor = when {
            statusText.startsWith("connected") -> Color.rgb(120, 230, 160)
            statusText.contains("buffering") -> Color.rgb(240, 210, 100)
            else -> Color.rgb(240, 150, 120)
        }
        drawFitted(canvas, statusText, width / 2f, height - dp(196f), width - dp(40f), sp(12f), statusColor)

        // 指标行
        val scoreValue = score
        val emaValue = scoreEma
        val metrics = if (scoreValue == null) {
            "等待脑电数据…"
        } else {
            "ρ 当前 %.2f   平滑 %.2f   阈值 %.2f   连续 %d/%d".format(
                scoreValue, emaValue ?: scoreValue, threshold, consecutive, requiredConsecutive,
            )
        }
        drawFitted(canvas, metrics, width / 2f, height - dp(164f), width - dp(40f), sp(15f), Color.WHITE)
        drawFitted(
            canvas, "已触发 $triggerCount 次", width / 2f, height - dp(130f), width - dp(40f), sp(18f),
            Color.rgb(200, 230, 220),
        )

        // 校准/使用提示
        val calibrationMessage = calibrationText
        val hint = calibrationMessage
            ?: "盯住闪块 → 检测到 ${frequencyHz.toInt()} Hz 响应触发一次；移开视线后自动重新就绪"
        drawFitted(canvas, hint, width / 2f, height - dp(96f), width - dp(32f), sp(13f), Color.rgb(150, 175, 185))

        if (calibrationMessage != null) {
            fillPaint.color = Color.argb(160, 0, 0, 0)
            canvas.drawRect(0f, height - dp(140f), width.toFloat(), height - dp(56f), fillPaint)
            drawFitted(
                canvas, calibrationMessage, width / 2f, height - dp(92f), width - dp(32f), sp(18f),
                Color.rgb(255, 230, 120),
            )
        }
    }

    private fun squareWaveOn(nowNanos: Long): Boolean {
        val elapsedSeconds = (nowNanos - phaseStartNanos) / 1_000_000_000.0
        val cycles = elapsedSeconds * frequencyHz
        return cycles - floor(cycles) < 0.5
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
