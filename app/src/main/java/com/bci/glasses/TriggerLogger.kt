package com.bci.glasses

import java.io.File

/**
 * 时间戳 trigger 记录器。
 *
 * 每次会话写一个 trigger_<会话>.csv，所有算法共用，便于和 BDF 离线对齐：
 *   code,name,trial,target,algorithm,t_mono_ns,t_wall_ms,t_frame_ns
 *
 * 事件码：
 *   10 session_start   20 trial_start    21-24 target_onset（8.6/10/12/15Hz）
 *   30 selection       31 action_start   32 action_done
 *   40 correction      50 trial_end      60 session_end
 */
class TriggerLogger(private val dir: File, private val sessionStamp: String) {
    private val file = File(dir, "trigger_$sessionStamp.csv")
    private val lock = Any()

    init {
        if (!file.exists() || file.length() == 0L) {
            runCatching { file.writeText(HEADER + "\n") }
        }
    }

    fun path(): String = file.absolutePath

    @Synchronized
    fun log(
        code: Int,
        name: String,
        trial: Int,
        target: String,
        algorithm: String,
        monoNs: Long,
        wallMs: Long,
        frameNs: Long,
    ) {
        val line = listOf(
            code.toString(),
            name,
            trial.toString(),
            csv(target),
            algorithm,
            monoNs.toString(),
            wallMs.toString(),
            frameNs.toString(),
            ExperimentMeta.PARTICIPANT_ID,
            sessionStamp,
            ExperimentMeta.APP_VERSION,
        ).joinToString(",")
        runCatching {
            synchronized(lock) { file.appendText(line + "\n") }
        }
    }

    private fun csv(value: String): String {
        if (value.contains(',') || value.contains('"') || value.contains('\n')) {
            return "\"" + value.replace("\"", "\"\"") + "\""
        }
        return value
    }

    companion object {
        const val HEADER = "code,name,trial,target,algorithm,t_mono_ns,t_wall_ms,t_frame_ns,participant,session_id,app_version"
        const val SESSION_START = 10
        const val TRIAL_START = 20
        const val TARGET_ONSET_BASE = 21
        const val CONTROL_ONSET = 25
        const val SELECTION = 30
        const val ACTION_START = 31
        const val ACTION_DONE = 32
        const val CORRECTION = 40
        const val ABSTAIN = 41
        const val TRIAL_END = 50
        const val SESSION_END = 60
    }
}
