package com.bci.glasses

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Choreographer
import android.view.View
import kotlin.math.round

@SuppressLint("ViewConstructor")
class StimulusDashboardView(
    context: Context,
    private val profileName: String,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val arrowPath = Path()
    private val target = RectF()
    private var sourceStatus = "connecting"
    private var diagnostics = WindowDiagnostics(0, 0, 0.0, 0.0)

    // SSVEP 视觉状态
    private var visualState: CalibrationVisualState? = null
    private var phaseStartedAtNanos = 0L
    private var pendingEvent: CalibrationFrameEvent? = null
    private var frameListener: ((CalibrationFrameEvent) -> Unit)? = null

    // MI 运动想象视觉状态
    private var miVisualState: MiVisualState? = null
    private var miPhaseStartedAtNanos = 0L
    private var pendingMiEvent: MiFrameEvent? = null
    private var miFrameListener: ((MiFrameEvent) -> Unit)? = null

    private var frameTimeNanos = 0L
    private var lastFrameNanos = 0L
    private var timingStartNanos = 0L
    private var renderedFrames = 0L
    private var droppedFrames = 0L
    private var running = false
    @Volatile private var timing = StimulusTimingStatus.measuring()
    private val timingEvaluator = StimulusTimingEvaluator()

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(now: Long) {
            if (!running) return
            frameTimeNanos = now
            measureTiming(now)
            invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun updateDataSource(status: String) {
        sourceStatus = status
        invalidate()
    }

    fun updateDiagnostics(value: WindowDiagnostics) {
        diagnostics = value
        invalidate()
    }

    fun stimulusTimingStatus(): StimulusTimingStatus = timing

    // --- SSVEP 回调与状态更新 ---
    fun setCalibrationFrameListener(listener: ((CalibrationFrameEvent) -> Unit)?) {
        frameListener = listener
    }

    fun updateCalibrationVisual(
        state: CalibrationVisualState,
        eventType: String? = null,
        eventCode: Int? = null,
    ) {
        if (visualState?.trialId != state.trialId || visualState?.phase != state.phase) {
            phaseStartedAtNanos = System.nanoTime()
        }
        visualState = state
        if (eventType != null && eventCode != null) pendingEvent = CalibrationFrameEvent(state, eventType, eventCode)
        if (state.phase == CalibrationVisualPhase.ACTIVE) resetTiming()
        invalidate()
    }

    fun clearCalibrationVisual() {
        visualState = null
        pendingEvent = null
        invalidate()
    }

    // --- MI 回调与状态更新 ---
    fun setMiFrameListener(listener: ((MiFrameEvent) -> Unit)?) {
        miFrameListener = listener
    }

    fun updateMiVisual(
        state: MiVisualState,
        eventType: String? = null,
        eventCode: Int? = null,
    ) {
        if (miVisualState?.trialId != state.trialId || miVisualState?.phase != state.phase) {
            miPhaseStartedAtNanos = System.nanoTime()
        }
        miVisualState = state
        if (eventType != null && eventCode != null) pendingMiEvent = MiFrameEvent(state, eventType, eventCode)
        if (state.phase == MiVisualPhase.ACTIVE) resetTiming()
        invalidate()
    }

    fun clearMiVisual() {
        miVisualState = null
        pendingMiEvent = null
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        running = true
        resetTiming()
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    override fun onDetachedFromWindow() {
        running = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val targetWidth = w * PersonalCaptureSpec.TARGET_WIDTH_RATIO.toFloat()
        val targetHeight = (h * PersonalCaptureSpec.TARGET_HEIGHT_RATIO.toFloat())
            .coerceAtMost(h - dp(230f))
            .coerceAtLeast(1f)
        val centerY = (dp(78f) + h - dp(150f)) / 2f
        target.set(
            (w - targetWidth) / 2f, centerY - targetHeight / 2f,
            (w + targetWidth) / 2f, centerY + targetHeight / 2f,
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(15, 23, 25))
        val now = frameTimeNanos.takeIf { it > 0L } ?: System.nanoTime()

        when {
            miVisualState != null -> drawMiVisual(canvas, now)
            visualState != null -> drawSsvepVisual(canvas, now)
            else -> drawStandbyVisual(canvas)
        }

        // 分发 SSVEP 帧事件
        pendingEvent?.let { pending ->
            pendingEvent = null
            post { frameListener?.invoke(pending.copy(frameTimeNanos = now)) }
        }

        // 分发 MI 帧事件
        pendingMiEvent?.let { pending ->
            pendingMiEvent = null
            post { miFrameListener?.invoke(pending.copy(frameTimeNanos = now)) }
        }
    }

    private fun drawMiVisual(canvas: Canvas, now: Long) {
        val state = miVisualState ?: return
        val elapsed = (now - miPhaseStartedAtNanos).coerceAtLeast(0L)
        val centerX = target.centerX()
        val centerY = target.centerY()
        val remainingMillis = when (state.phase) {
            MiVisualPhase.PREPARE -> MiCalibrationSpec.PREPARE_MILLIS
            MiVisualPhase.CUE -> MiCalibrationSpec.CUE_MILLIS
            MiVisualPhase.ACTIVE -> state.activeDurationMillis
            MiVisualPhase.REST -> MiCalibrationSpec.REST_MILLIS
        }
        val remainingSec = ((remainingMillis - elapsed / 1_000_000L).coerceAtLeast(0L) + 999) / 1000

        // 按任务模态区分配色（REST 蓝灰 / ME 暖橙红 / MI 青绿），彻底杜绝动作与想象混淆
        val isRest = state.modality == MiTaskModality.REST
        val isMe = state.modality == MiTaskModality.ME
        fillPaint.color = when {
            isRest -> Color.rgb(18, 28, 42)
            isMe -> Color.rgb(42, 24, 18)
            else -> Color.rgb(18, 30, 32)
        }
        canvas.drawRoundRect(target, dp(12f), dp(12f), fillPaint)

        val blockText = if (state.practice) "练习" else "第 ${state.blockId} 组 · ${state.stageName}"
        val topTitle = when {
            isRest && state.phase == MiVisualPhase.ACTIVE -> "静息基线 · 闭眼放松"
            isRest -> "静息基线结束"
            state.phase == MiVisualPhase.PREPARE -> if (isMe) "【真实握拳 ME】注视十字 · 准备" else "【纯想象 MI】注视十字 · 准备"
            state.phase == MiVisualPhase.CUE -> if (isMe) "【真实动作 ME】${state.condition.shortName} 握紧海绵球" else "【纯想象 MI】${state.condition.shortName} 动觉想象"
            state.phase == MiVisualPhase.ACTIVE -> if (isMe) "【真实握拳中 ME】保持 ${state.condition.shortName} 用力" else "【纯想象中 MI】双手不动 · ${state.condition.shortName}"
            else -> "休息放松"
        }
        val titleColor = when {
            isRest -> Color.rgb(160, 210, 255)
            isMe -> Color.rgb(255, 190, 120)
            else -> Color.WHITE
        }
        drawFitted(canvas, topTitle, width / 2f, dp(48f), width - dp(40f), sp(21f), titleColor)

        // 中央图形绘制
        if (isRest) {
            if (state.phase == MiVisualPhase.ACTIVE) {
                drawFitted(canvas, "${remainingSec} s", centerX, centerY + dp(12f), target.width() - dp(24f), sp(56f), Color.rgb(130, 200, 255))
                drawFitted(canvas, "请闭眼全身放松，不要咬牙，保持静止", centerX, centerY + dp(72f), target.width() - dp(24f), sp(16f), Color.rgb(185, 210, 230))
            } else {
                drawFitted(canvas, "静息完成，请睁眼准备下一阶段", centerX, centerY, target.width() - dp(24f), sp(20f), Color.rgb(160, 215, 200))
            }
        } else {
            when (state.phase) {
                MiVisualPhase.PREPARE -> {
                    drawCross(canvas, centerX, centerY, dp(72f), dp(6f), Color.rgb(240, 245, 245))
                    val prepHint = if (isMe) "双手轻握海绵球 · 注视中心十字" else "双手空手放松 · 注视中心十字"
                    drawFitted(canvas, prepHint, centerX, centerY + dp(68f), target.width() - dp(24f), sp(15f), Color.rgb(180, 200, 200))
                }
                MiVisualPhase.CUE -> {
                    val isLeft = state.condition == MiCondition.LEFT_HAND
                    val cueColor = if (isMe) Color.rgb(255, 145, 50) else Color.rgb(255, 205, 45)
                    drawArrow(canvas, centerX, centerY, dp(96f), pointingLeft = isLeft, color = cueColor)
                    val cueHint = if (isMe) "准备【真实握紧】${state.condition.shortName}海绵球" else "准备【纯想象】${state.condition.shortName}握拳（手勿动）"
                    drawFitted(canvas, cueHint, centerX, centerY + dp(76f), target.width() - dp(24f), sp(17f), cueColor)
                }
                MiVisualPhase.ACTIVE -> {
                    val isLeft = state.condition == MiCondition.LEFT_HAND
                    val pulse = (kotlin.math.sin(elapsed / 1_000_000_000.0 * 6.0) * 0.15 + 0.85).toFloat()
                    val activeColor = if (isMe) Color.rgb(255, 105, 65) else Color.rgb(60, 230, 160)
                    drawArrow(canvas, centerX, centerY, dp(96f) * pulse, pointingLeft = isLeft, color = activeColor)
                    val activeHint = if (isMe) "持续【真实用力握拳】：${state.condition.shortName}..." else "持续【动觉想象握拳】：${state.condition.shortName}（手完全放松）..."
                    drawFitted(canvas, activeHint, centerX, centerY + dp(76f), target.width() - dp(24f), sp(17f), activeColor)
                }
                MiVisualPhase.REST -> {
                    drawFitted(canvas, "休息放松，可轻微眨眼", centerX, centerY, target.width() - dp(24f), sp(20f), Color.rgb(130, 160, 160))
                }
            }
        }

        // 底部试次与倒计时进度
        val trialText = if (isRest) {
            "静息基线 ($blockText)  ·  ${remainingSec} s"
        } else {
            "试次 ${state.trialId} / ${state.totalTrialsInBlock} ($blockText)  ·  ${remainingSec} s"
        }
        drawFitted(canvas, trialText, width / 2f, height - dp(120f), width - dp(36f), sp(16f), Color.WHITE)
        drawFitted(canvas, sourceStatus, width / 2f, height - dp(94f), width - dp(36f), sp(11f), Color.rgb(152, 208, 180))
        val footerHint = when {
            isRest -> "60s 静息基线 · 用于 SMR 与噪底评估"
            isMe -> "真实运动执行 ME · 握海绵球保持发力"
            else -> "左右手运动想象 MI · 动觉想象不发力"
        }
        drawFitted(
            canvas,
            footerHint,
            width / 2f, height - dp(72f), width - dp(24f), sp(10f), Color.rgb(166, 179, 177),
        )
    }

    private fun drawSsvepVisual(canvas: Canvas, now: Long) {
        val state = visualState ?: return
        val active = state.phase == CalibrationVisualPhase.ACTIVE
        val elapsed = (now - phaseStartedAtNanos).coerceAtLeast(0L)
        val on = active && squareWaveOn(elapsed)
        fillPaint.color = when {
            on -> Color.rgb(235, 239, 235)
            active -> Color.rgb(24, 32, 33)
            else -> Color.rgb(38, 56, 56)
        }
        canvas.drawRoundRect(target, dp(6f), dp(6f), fillPaint)
        val title = when (state.phase) {
            CalibrationVisualPhase.PREPARE -> "准备"
            CalibrationVisualPhase.ACTIVE -> "注视目标"
            CalibrationVisualPhase.REST -> "休息"
        }
        drawFitted(canvas, title, width / 2f, dp(48f), width - dp(40f), sp(23f), Color.WHITE)
        if (!active) {
            drawFitted(
                canvas, "11 Hz", target.centerX(), target.centerY() + sp(12f),
                target.width() - dp(24f), sp(32f), Color.WHITE,
            )
        }
        val trial = "${state.trialId} / ${state.totalTrialsInBlock}"
        val duration = when (state.phase) {
            CalibrationVisualPhase.PREPARE -> PersonalCaptureSpec.PREPARE_MILLIS
            CalibrationVisualPhase.ACTIVE -> PersonalCaptureSpec.ACTIVE_MILLIS
            CalibrationVisualPhase.REST -> PersonalCaptureSpec.REST_MILLIS
        }
        val remaining = "  ·  ${((duration - elapsed / 1_000_000L).coerceAtLeast(0L) + 999) / 1000} s"
        drawFitted(canvas, "试次 $trial$remaining", width / 2f, height - dp(120f), width - dp(36f), sp(16f), Color.WHITE)
        drawFitted(canvas, sourceStatus, width / 2f, height - dp(94f), width - dp(36f), sp(11f), Color.rgb(152, 208, 180))
        drawFitted(
            canvas, "$profileName  ·  ${timing.reason}",
            width / 2f, height - dp(72f), width - dp(24f), sp(9f), Color.rgb(166, 179, 177),
        )
    }

    private fun drawStandbyVisual(canvas: Canvas) {
        fillPaint.color = Color.rgb(24, 32, 33)
        canvas.drawRoundRect(target, dp(6f), dp(6f), fillPaint)
        drawFitted(canvas, "个人脑电标定采集", width / 2f, dp(48f), width - dp(40f), sp(23f), Color.WHITE)
        drawFitted(
            canvas, "SSVEP / MI 模式就绪", target.centerX(), target.centerY() + sp(10f),
            target.width() - dp(24f), sp(22f), Color.rgb(180, 210, 210),
        )
        drawFitted(canvas, "点击下方“开始采集”启动", width / 2f, height - dp(120f), width - dp(36f), sp(16f), Color.WHITE)
        drawFitted(canvas, sourceStatus, width / 2f, height - dp(94f), width - dp(36f), sp(11f), Color.rgb(152, 208, 180))
        drawFitted(
            canvas, "$profileName  ·  ${timing.reason}",
            width / 2f, height - dp(72f), width - dp(24f), sp(9f), Color.rgb(166, 179, 177),
        )
    }

    private fun drawCross(canvas: Canvas, cx: Float, cy: Float, size: Float, strokeWidth: Float, color: Int) {
        linePaint.color = color
        linePaint.strokeWidth = strokeWidth
        val half = size / 2f
        canvas.drawLine(cx - half, cy, cx + half, cy, linePaint)
        canvas.drawLine(cx, cy - half, cx, cy + half, linePaint)
    }

    private fun drawArrow(canvas: Canvas, cx: Float, cy: Float, size: Float, pointingLeft: Boolean, color: Int) {
        arrowPaint.color = color
        arrowPath.reset()
        val half = size / 2f
        val headLength = size * 0.45f
        val shaftHalfWidth = size * 0.16f

        if (pointingLeft) {
            // 向左箭头
            arrowPath.moveTo(cx - half, cy)
            arrowPath.lineTo(cx - half + headLength, cy - half * 0.75f)
            arrowPath.lineTo(cx - half + headLength, cy - shaftHalfWidth)
            arrowPath.lineTo(cx + half, cy - shaftHalfWidth)
            arrowPath.lineTo(cx + half, cy + shaftHalfWidth)
            arrowPath.lineTo(cx - half + headLength, cy + shaftHalfWidth)
            arrowPath.lineTo(cx - half + headLength, cy + half * 0.75f)
            arrowPath.close()
        } else {
            // 向右箭头
            arrowPath.moveTo(cx + half, cy)
            arrowPath.lineTo(cx + half - headLength, cy - half * 0.75f)
            arrowPath.lineTo(cx + half - headLength, cy - shaftHalfWidth)
            arrowPath.lineTo(cx - half, cy - shaftHalfWidth)
            arrowPath.lineTo(cx - half, cy + shaftHalfWidth)
            arrowPath.lineTo(cx + half - headLength, cy + shaftHalfWidth)
            arrowPath.lineTo(cx + half - headLength, cy + half * 0.75f)
            arrowPath.close()
        }
        canvas.drawPath(arrowPath, arrowPaint)
    }

    private fun squareWaveOn(elapsedNanos: Long): Boolean {
        val cycles = elapsedNanos / 1_000_000_000.0 * PersonalCaptureSpec.TARGET_FREQUENCY_HZ
        return cycles - kotlin.math.floor(cycles) < PersonalCaptureSpec.DUTY_CYCLE
    }

    private fun measureTiming(now: Long) {
        val refresh = display?.refreshRate?.coerceAtLeast(1f)?.toDouble() ?: 60.0
        if (timingStartNanos == 0L) timingStartNanos = now
        renderedFrames++
        if (lastFrameNanos != 0L) {
            droppedFrames += (round((now - lastFrameNanos) / (1_000_000_000.0 / refresh)).toLong() - 1L)
                .coerceAtLeast(0)
        }
        lastFrameNanos = now
        val duration = now - timingStartNanos
        if (duration >= 2_000_000_000L) {
            timing = timingEvaluator.evaluate(refresh, renderedFrames, droppedFrames, duration)
            timingStartNanos = now
            renderedFrames = 0L
            droppedFrames = 0L
        }
    }

    private fun resetTiming() {
        lastFrameNanos = 0L
        timingStartNanos = 0L
        renderedFrames = 0L
        droppedFrames = 0L
        timing = StimulusTimingStatus.measuring(display?.refreshRate?.toDouble() ?: 0.0)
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

    private fun dp(value: Float) = value * density
    private fun sp(value: Float) = value * resources.displayMetrics.scaledDensity
}
