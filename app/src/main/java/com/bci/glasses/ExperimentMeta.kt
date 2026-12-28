package com.bci.glasses

/**
 * 当前阶段所有实验数据都来自同一名被试（用户本人）。
 * 之后做个人化（阈值/模板/TRCA/融合/profile）时只使用这个 participant 的数据，
 * 不要把其他人的数据混进来训练或评估。
 */
object ExperimentMeta {
    const val PARTICIPANT_ID = "self"
    const val APP_VERSION = "0.15.1-prototype"
}
