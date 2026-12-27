package com.bci.glasses

import kotlin.random.Random

/**
 * 试次任务模态：静息基线（REST）、纯运动想象（MI）与真实握拳执行（ME）。
 */
enum class MiTaskModality(
    val code: String,
    val displayName: String,
) {
    REST("REST", "静息基线"),
    MI("MI", "纯运动想象"),
    ME("ME", "真实握拳执行"),
}

/**
 * 运动想象/运动执行条件枚举：左手 (0) 与右手 (1)。
 */
enum class MiCondition(
    val label: Int,
    val cueCode: Int,
    val activeCode: Int,
    val offsetCode: Int,
    val displayName: String,
    val shortName: String,
) {
    LEFT_HAND(
        label = 0,
        cueCode = MiCalibrationSpec.EventCodes.CUE_LEFT,
        activeCode = MiCalibrationSpec.EventCodes.ACTIVE_LEFT,
        offsetCode = MiCalibrationSpec.EventCodes.ACTIVE_OFFSET,
        displayName = "左手运动想象",
        shortName = "左手",
    ),
    RIGHT_HAND(
        label = 1,
        cueCode = MiCalibrationSpec.EventCodes.CUE_RIGHT,
        activeCode = MiCalibrationSpec.EventCodes.ACTIVE_RIGHT,
        offsetCode = MiCalibrationSpec.EventCodes.ACTIVE_OFFSET,
        displayName = "右手运动想象",
        shortName = "右手",
    );

    fun cueCodeFor(modality: MiTaskModality): Int = when (modality) {
        MiTaskModality.ME -> if (this == LEFT_HAND) MiCalibrationSpec.EventCodes.ME_CUE_LEFT else MiCalibrationSpec.EventCodes.ME_CUE_RIGHT
        else -> cueCode
    }

    fun activeCodeFor(modality: MiTaskModality): Int = when (modality) {
        MiTaskModality.ME -> if (this == LEFT_HAND) MiCalibrationSpec.EventCodes.ME_ACTIVE_LEFT else MiCalibrationSpec.EventCodes.ME_ACTIVE_RIGHT
        MiTaskModality.REST -> MiCalibrationSpec.EventCodes.RESTING_START
        MiTaskModality.MI -> activeCode
    }

    fun offsetCodeFor(modality: MiTaskModality): Int = when (modality) {
        MiTaskModality.ME -> MiCalibrationSpec.EventCodes.ME_ACTIVE_OFFSET
        MiTaskModality.REST -> MiCalibrationSpec.EventCodes.RESTING_END
        MiTaskModality.MI -> offsetCode
    }
}

/**
 * 运动想象试次内的视觉阶段。
 */
enum class MiVisualPhase {
    PREPARE,    // 准备期：注视中心十字
    CUE,        // 提示期：左/右箭头指示
    ACTIVE,     // 任务期：保持运动想象 / 真实握拳 / 闭眼静息
    REST,       // 休息期：放松
}

/**
 * 传递给 UI 渲染的视觉状态。
 */
data class MiVisualState(
    val blockId: Int,
    val trialId: Int,
    val totalTrialsInBlock: Int,
    val condition: MiCondition,
    val phase: MiVisualPhase,
    val practice: Boolean,
    val modality: MiTaskModality = MiTaskModality.MI,
    val stageName: String = "MI",
    val activeDurationMillis: Long = MiCalibrationSpec.ACTIVE_MILLIS,
)

/**
 * 绑定屏幕刷新 VSync 的帧事件。
 */
data class MiFrameEvent(
    val visualState: MiVisualState,
    val eventType: String,
    val eventCode: Int,
    val frameTimeNanos: Long = 0L,
)

/**
 * 单个试次定义。
 */
data class MiTrial(
    val blockId: Int,
    val trialId: Int,
    val condition: MiCondition,
    val practice: Boolean,
    val modality: MiTaskModality = MiTaskModality.MI,
    val stageName: String = "MI",
    val activeDurationMillis: Long = MiCalibrationSpec.ACTIVE_MILLIS,
)

/**
 * 单个实验区块定义。
 */
data class MiBlock(
    val blockId: Int,
    val practice: Boolean,
    val trials: List<MiTrial>,
    val modality: MiTaskModality = MiTaskModality.MI,
    val stageName: String = "MI",
)

/**
 * 完整实验计划。
 */
data class MiPlan(
    val seed: Long,
    val practiceBlock: MiBlock?,
    val formalBlocks: List<MiBlock>,
    val protocolMode: String = "MI_STANDARD",
) {
    val totalFormalTrials: Int
        get() = formalBlocks.sumOf { block ->
            if (block.modality == MiTaskModality.REST) 0 else block.trials.size
        }
}

/**
 * 运动想象与 ME 教 MI 1人预实验计划工厂：生成严格 1:1 均衡的随机试次序列。
 */
object MiPlanFactory {
    private const val PRACTICE_SALT = 0x5A5A5A5AL

    fun create(
        seed: Long,
        blockCount: Int = MiCalibrationSpec.DEFAULT_BLOCK_COUNT,
        trialsPerBlock: Int = MiCalibrationSpec.DEFAULT_TRIALS_PER_BLOCK,
        withPractice: Boolean = false,
    ): MiPlan {
        require(blockCount in 1..10) { "区块数量必须在 1 到 10 之间" }
        require(trialsPerBlock >= 2 && trialsPerBlock % 2 == 0) { "每区块试次数必须为偶数且至少为 2" }

        val practiceBlock = if (withPractice) {
            val practiceConditions = mutableListOf(
                MiCondition.LEFT_HAND, MiCondition.LEFT_HAND,
                MiCondition.RIGHT_HAND, MiCondition.RIGHT_HAND,
            ).also { it.shuffle(Random(seed xor PRACTICE_SALT)) }

            MiBlock(
                blockId = 0,
                practice = true,
                trials = practiceConditions.mapIndexed { index, condition ->
                    MiTrial(blockId = 0, trialId = index + 1, condition = condition, practice = true)
                },
            )
        } else null

        val rng = Random(seed)
        val formalBlocks = (1..blockCount).map { blockId ->
            val perClass = trialsPerBlock / 2
            val conditions = ArrayList<MiCondition>(trialsPerBlock).apply {
                repeat(perClass) { add(MiCondition.LEFT_HAND) }
                repeat(perClass) { add(MiCondition.RIGHT_HAND) }
                shuffle(rng)
            }
            MiBlock(
                blockId = blockId,
                practice = false,
                trials = conditions.mapIndexed { index, condition ->
                    MiTrial(blockId = blockId, trialId = index + 1, condition = condition, practice = false)
                },
            )
        }

        return MiPlan(seed = seed, practiceBlock = practiceBlock, formalBlocks = formalBlocks)
    }

    /**
     * 生成「ME 教 MI 1人预实验」完整 5 区块计划：
     *   Block 1: RESTING    — 60 秒闭眼静息基线
     *   Block 2: CAL_MI     — 8 次裸 MI（4左/4右，未触碰海绵球前的纯净基线，K=4）
     *   Block 3: CAL_ME     — 12 次真实握拳 ME（6左/6右，握海绵球）
     *   Block 4: MI_BLOCK_1 — 20 次纯 MI 第 1 组（10左/10右，冷启动评测 + 增量池）
     *   Block 5: MI_BLOCK_2 — 20 次纯 MI 第 2 组（10左/10右，交棒/撤架评测）
     */
    fun createMeTeachesMiPilot(seed: Long): MiPlan {
        val rng = Random(seed)

        fun balancedConditions(nTrials: Int): List<MiCondition> {
            require(nTrials >= 2 && nTrials % 2 == 0)
            val perClass = nTrials / 2
            val base = ArrayList<MiCondition>(nTrials).apply {
                repeat(perClass) { add(MiCondition.LEFT_HAND) }
                repeat(perClass) { add(MiCondition.RIGHT_HAND) }
            }
            repeat(40) {
                base.shuffle(rng)
                var maxRun = 1
                var curRun = 1
                for (i in 1 until base.size) {
                    if (base[i] == base[i - 1]) {
                        curRun += 1
                        if (curRun > maxRun) maxRun = curRun
                    } else {
                        curRun = 1
                    }
                }
                if (maxRun <= 3) return base.toList()
            }
            return base.toList()
        }

        fun motorBlock(blockId: Int, stageName: String, modality: MiTaskModality, nTrials: Int): MiBlock {
            val conditions = balancedConditions(nTrials)
            return MiBlock(
                blockId = blockId,
                practice = false,
                modality = modality,
                stageName = stageName,
                trials = conditions.mapIndexed { idx, cond ->
                    MiTrial(
                        blockId = blockId,
                        trialId = idx + 1,
                        condition = cond,
                        practice = false,
                        modality = modality,
                        stageName = stageName,
                        activeDurationMillis = MiCalibrationSpec.ACTIVE_MILLIS,
                    )
                },
            )
        }

        val restingBlock = MiBlock(
            blockId = 1,
            practice = false,
            modality = MiTaskModality.REST,
            stageName = "RESTING",
            trials = listOf(
                MiTrial(
                    blockId = 1,
                    trialId = 1,
                    condition = MiCondition.LEFT_HAND,
                    practice = false,
                    modality = MiTaskModality.REST,
                    stageName = "RESTING",
                    activeDurationMillis = MiCalibrationSpec.RESTING_BASELINE_MILLIS,
                ),
            ),
        )

        val blocks = listOf(
            restingBlock,
            motorBlock(2, "CAL_MI", MiTaskModality.MI, MiCalibrationSpec.PILOT_CAL_MI_TRIALS),
            motorBlock(3, "CAL_ME", MiTaskModality.ME, MiCalibrationSpec.PILOT_CAL_ME_TRIALS),
            motorBlock(4, "MI_BLOCK_1", MiTaskModality.MI, MiCalibrationSpec.PILOT_MI_BLOCK_TRIALS),
            motorBlock(5, "MI_BLOCK_2", MiTaskModality.MI, MiCalibrationSpec.PILOT_MI_BLOCK_TRIALS),
        )

        return MiPlan(
            seed = seed,
            practiceBlock = null,
            formalBlocks = blocks,
            protocolMode = "ME_TEACHES_MI_PILOT_1P",
        )
    }
}
