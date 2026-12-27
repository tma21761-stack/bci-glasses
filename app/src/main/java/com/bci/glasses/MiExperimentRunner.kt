package com.bci.glasses

import android.os.Handler

/**
 * 运动想象 / ME 教 MI 实验事件监听接口。
 */
interface MiExperimentListener {
    fun onBlockStarted(block: MiBlock)
    fun onVisualState(state: MiVisualState, eventType: String? = null, eventCode: Int? = null)
    fun onTrialEnded(trial: MiTrial)
    fun onBlockFinished(block: MiBlock, hasNextBlock: Boolean)
}

/**
 * 运动想象与 ME 教 MI 实验运行调度器：
 * - MI / ME 试次：PREPARE (2.0s) -> CUE (1.25s) -> ACTIVE (3.75s) -> REST (2.0s)
 * - RESTING 静息区块：ACTIVE (60.0s 闭眼静息) -> REST (2.0s)
 */
class MiExperimentRunner(
    private val handler: Handler,
    plan: MiPlan,
    private val listener: MiExperimentListener,
) {
    private val allBlocks = listOfNotNull(plan.practiceBlock) + plan.formalBlocks
    private var blockIndex = -1
    private var trialIndex = 0
    private var running = false
    private var waitingForBlockConfirmation = false

    fun start() {
        check(!running) { "MI 实验调度器已在运行中" }
        running = true
        blockIndex = 0
        startCurrentBlock()
    }

    fun continueNextBlock() {
        if (!running || !waitingForBlockConfirmation) return
        waitingForBlockConfirmation = false
        blockIndex += 1
        startCurrentBlock()
    }

    fun cancel() {
        running = false
        waitingForBlockConfirmation = false
        handler.removeCallbacksAndMessages(this)
    }

    fun isRunning(): Boolean = running

    fun nextBlockPreview(): MiBlock? = allBlocks.getOrNull(blockIndex + 1)

    private fun startCurrentBlock() {
        if (!running || blockIndex !in allBlocks.indices) return
        trialIndex = 0
        val block = allBlocks[blockIndex]
        listener.onBlockStarted(block)
        startCurrentTrial()
    }

    private fun startCurrentTrial() {
        if (!running) return
        val block = allBlocks[blockIndex]
        if (trialIndex >= block.trials.size) {
            waitingForBlockConfirmation = blockIndex < allBlocks.lastIndex
            listener.onBlockFinished(block, waitingForBlockConfirmation)
            if (!waitingForBlockConfirmation) running = false
            return
        }
        val trial = block.trials[trialIndex]
        val totalTrials = block.trials.size

        if (trial.modality == MiTaskModality.REST) {
            // 60 秒闭眼静息基线
            listener.onVisualState(
                visual(trial, MiVisualPhase.ACTIVE, totalTrials),
                eventType = "RESTING_START",
                eventCode = MiCalibrationSpec.EventCodes.RESTING_START,
            )
            post(trial.activeDurationMillis) { leaveResting(trial, totalTrials) }
            return
        }

        // 阶段 1：PREPARE (2.0s) - 注视中心十字
        listener.onVisualState(
            visual(trial, MiVisualPhase.PREPARE, totalTrials),
            eventType = "PREPARE_ONSET",
            eventCode = MiCalibrationSpec.EventCodes.TRIAL_START,
        )
        post(MiCalibrationSpec.PREPARE_MILLIS) { enterCue(trial, totalTrials) }
    }

    private fun leaveResting(trial: MiTrial, totalTrials: Int) {
        if (!running) return
        listener.onVisualState(
            visual(trial, MiVisualPhase.REST, totalTrials),
            eventType = "RESTING_END",
            eventCode = MiCalibrationSpec.EventCodes.RESTING_END,
        )
        post(MiCalibrationSpec.REST_MILLIS) {
            if (!running) return@post
            listener.onTrialEnded(trial)
            trialIndex += 1
            startCurrentTrial()
        }
    }

    private fun enterCue(trial: MiTrial, totalTrials: Int) {
        if (!running) return
        // 阶段 2：CUE (1.25s) - 左右箭头提示
        listener.onVisualState(
            visual(trial, MiVisualPhase.CUE, totalTrials),
            eventType = "CUE_ONSET",
            eventCode = trial.condition.cueCodeFor(trial.modality),
        )
        post(MiCalibrationSpec.CUE_MILLIS) { enterActive(trial, totalTrials) }
    }

    private fun enterActive(trial: MiTrial, totalTrials: Int) {
        if (!running) return
        // 阶段 3：ACTIVE (3.75s) - 保持运动想象或真实握拳
        listener.onVisualState(
            visual(trial, MiVisualPhase.ACTIVE, totalTrials),
            eventType = "ACTIVE_ONSET",
            eventCode = trial.condition.activeCodeFor(trial.modality),
        )
        post(trial.activeDurationMillis) { leaveActive(trial, totalTrials) }
    }

    private fun leaveActive(trial: MiTrial, totalTrials: Int) {
        if (!running) return
        // 阶段 4：REST (2.0s) - 放松休息
        listener.onVisualState(
            visual(trial, MiVisualPhase.REST, totalTrials),
            eventType = "ACTIVE_OFFSET",
            eventCode = trial.condition.offsetCodeFor(trial.modality),
        )
        post(MiCalibrationSpec.REST_MILLIS) {
            if (!running) return@post
            listener.onVisualState(
                visual(trial, MiVisualPhase.REST, totalTrials),
                eventType = "REST_END",
                eventCode = MiCalibrationSpec.EventCodes.REST_END,
            )
            post(FRAME_DELIVERY_GRACE_MILLIS) {
                if (!running) return@post
                listener.onTrialEnded(trial)
                trialIndex += 1
                startCurrentTrial()
            }
        }
    }

    private fun visual(trial: MiTrial, phase: MiVisualPhase, totalTrials: Int) = MiVisualState(
        blockId = trial.blockId,
        trialId = trial.trialId,
        totalTrialsInBlock = totalTrials,
        condition = trial.condition,
        phase = phase,
        practice = trial.practice,
        modality = trial.modality,
        stageName = trial.stageName,
        activeDurationMillis = trial.activeDurationMillis,
    )

    private fun post(delayMillis: Long, action: () -> Unit) {
        handler.postAtTime(Runnable(action), this, android.os.SystemClock.uptimeMillis() + delayMillis)
    }

    companion object {
        private const val FRAME_DELIVERY_GRACE_MILLIS = 50L
    }
}
