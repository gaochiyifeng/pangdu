package cn.pocket.assistant.device

import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

internal data class MediaVolumeState(val index: Int, val minimum: Int, val maximum: Int, val muted: Boolean, val fixed: Boolean) {
    init { require(minimum >= 0 && maximum >= minimum && index in minimum..maximum) { "系统返回了无效的媒体音量范围。" } }
    val percent: Int get() = DeviceValueRules.volumePercent(index, minimum, maximum)
    val exactPercent: Double get() = if (maximum == minimum) 0.0 else (index - minimum) * 100.0 / (maximum - minimum)
}

internal interface MediaVolumePort {
    fun read(): MediaVolumeState
    fun setIndex(index: Int)
}

/** One write, bounded readback. Observed changes alone never establish who changed the volume. */
internal class MediaVolumeControl(
    private val port: MediaVolumePort,
    private val elapsedRealtime: () -> Long,
    private val pause: suspend (Long) -> Unit = { delay(it) }
) {
    internal data class Sample(val atMs: Long, val state: MediaVolumeState)

    suspend fun execute(percent: Int?, authorized: () -> Unit): JSONObject {
        authorized(); coroutineContext.ensureActive()
        val before = port.read()
        val target = percent?.let { DeviceValueRules.volumeIndex(it, before.minimum, before.maximum) }
        val start = elapsedRealtime()
        val samples = mutableListOf(Sample(0, before))
        if (percent == null) return result(null, null, before, samples, false, false, "observed")
        if (before.fixed) return result(percent, target, before, samples, false, false, "volume_fixed")
        authorized(); coroutineContext.ensureActive()
        try { port.setIndex(requireNotNull(target)) }
        catch (_: SecurityException) { return result(percent, target, before, samples, false, false, "permission_denied") }

        var last = before
        var unchangedSince = start
        var stable = false
        do {
            pause(POLL_MS); coroutineContext.ensureActive(); authorized()
            val state = port.read()
            val now = elapsedRealtime()
            if (state != last) { last = state; unchangedSince = now }
            samples += Sample((now - start).coerceAtLeast(0), state)
            stable = now - unchangedSince >= STABLE_MS
            // Mismatching values are observed for the whole deadline. A stale initial value
            // must not be treated as failure after only the old 100 ms delay.
            if (stable && state.index == target && samples.all { sameRange(before, it.state) }) break
        } while (elapsedRealtime() - start < TIMEOUT_MS)
        authorized(); coroutineContext.ensureActive()
        val actual = samples.last().state
        val outcome = when {
            samples.any { !sameRange(before, it.state) } -> "volume_range_changed"
            !stable -> "readback_unstable"
            actual.index == target -> if (abs(actual.exactPercent - percent) > 0.000001) "rounded_target_observed" else "target_observed"
            else -> "target_not_observed"
        }
        return result(percent, target, before, samples, stable, true, outcome)
    }

    private fun sameRange(first: MediaVolumeState, last: MediaVolumeState) = first.minimum == last.minimum && first.maximum == last.maximum

    private fun result(percent: Int?, target: Int?, before: MediaVolumeState, samples: List<Sample>, stable: Boolean,
        submitted: Boolean, outcome: String): JSONObject {
        val actual = samples.last().state
        val verified = outcome in setOf("observed", "target_observed", "rounded_target_observed")
        val message = when (outcome) {
            "observed" -> "当前系统媒体音量为 ${actual.percent}%（${actual.index}/${actual.maximum}）。"
            "target_observed" -> "已稳定读回目标媒体音量 ${actual.percent}%（${actual.index}/${actual.maximum}）。"
            "rounded_target_observed" -> "已稳定读回最接近请求的公开整数档位：${actual.index}/${actual.maximum}，约 ${actual.percent}%；请求为 $percent%。"
            "volume_fixed" -> "AudioManager 明确报告固定音量策略，未提交设置。"
            "permission_denied" -> "Android 抛出 SecurityException，未确认设置成功；不能据此确定是勿扰还是其他权限限制。"
            "volume_range_changed" -> "观察期间系统音量范围变化，未确认原目标；当前为 ${actual.percent}%。"
            "readback_unstable" -> "音量读回仍在变化，未确认目标已达到；最后读到 ${actual.percent}%。"
            else -> "已提交 $percent% 的媒体音量请求，但稳定读回为 ${actual.percent}%（${actual.index}/${actual.maximum}），未达到目标。原因未知；读回变化可能来自用户或其他应用，不能归因本次操作。"
        }
        return JSONObject().put("ok", verified).put("verified", verified).put("code", outcome)
            .put("route", "background_android_api").put("stream", "media").put("command_submitted", submitted)
            .put("requested_percent", percent ?: JSONObject.NULL).put("requested_index", target ?: JSONObject.NULL)
            .put("target_index_observed", target != null && stable && verified)
            .put("requested_percent_exactly_observed", percent != null && stable && verified && abs(actual.exactPercent - percent) <= 0.000001)
            .put("index_before", before.index).put("actual_index", actual.index)
            .put("min_index", actual.minimum).put("max_index", actual.maximum)
            .put("actual_percent", actual.percent).put("actual_percent_exact", actual.exactPercent)
            .put("muted_observed", actual.muted).put("fixed_volume_observed", actual.fixed)
            .put("readback_stable", stable).put("readback_elapsed_ms", samples.last().atMs)
            .put("observed_change", before != actual).put("change_attribution", "not_established")
            .put("cause", when (outcome) { "volume_fixed" -> "audio_manager_fixed_policy"; "permission_denied" -> "security_exception"; else -> "not_determined" })
            .put("readback_samples", JSONArray(samples.map { sample -> JSONObject().put("elapsed_ms", sample.atMs)
                .put("index", sample.state.index).put("min_index", sample.state.minimum).put("max_index", sample.state.maximum)
                .put("muted", sample.state.muted) }))
            .put("message", message)
            .put("interpretation", "For set_volume, only verified=true confirms the target index was observed. Never infer Do Not Disturb, a volume lock, hidden step size, or successful control from a mismatch or observed change. Do not automatically repeat the write.")
    }

    companion object {
        const val POLL_MS = 100L
        const val STABLE_MS = 300L
        const val TIMEOUT_MS = 1_500L
    }
}
