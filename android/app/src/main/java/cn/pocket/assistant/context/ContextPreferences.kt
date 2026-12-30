package cn.pocket.assistant.context

import android.content.Context
import java.security.MessageDigest

class ContextPreferences(context: Context) {
    private val preferences = context.getSharedPreferences("pangdu_context_preferences", Context.MODE_PRIVATE)
    fun has(connectionId: String, modelId: String) = contains(key(connectionId, modelId))
    private fun contains(key: String) = preferences.contains("window_$key") || preferences.contains("automatic_$key") ||
        preferences.contains("threshold_$key")

    // A conversation can contain a copy of inherited defaults. Never promote it to a model
    // override on restart after an explicit reset or after a broader default has been set.
    fun shouldMigrate(connectionId: String, modelId: String, providerId: String?): Boolean =
        !has(connectionId, modelId) && !preferences.getBoolean("inherit_${key(connectionId, modelId)}", false) &&
            !has(connectionId, "") && (providerId == null || !has("provider:$providerId", ""))

    private fun read(key: String) = ContextOptions(
        preferences.getInt("window_$key", 0).takeIf { it in ContextBudget.MIN_MANUAL_CONTEXT..ContextBudget.MAX_MANUAL_CONTEXT },
        preferences.getBoolean("automatic_$key", true), preferences.getInt("threshold_$key", 82).coerceIn(50, 95))

    fun get(connectionId: String, modelId: String, providerId: String? = null): ContextOptions {
        val candidates = listOf(key(connectionId, modelId), key(connectionId, "")) +
            listOfNotNull(providerId?.let { key("provider:$it", "") })
        return candidates.firstOrNull(::contains)?.let(::read) ?: ContextOptions()
    }
    fun source(connectionId: String, modelId: String, providerId: String?): String = when {
        has(connectionId, modelId) -> preferences.getString("source_${key(connectionId, modelId)}", null) ?: "此中转的当前模型"
        has(connectionId, "") -> "继承此中转默认设置"
        providerId != null && has("provider:$providerId", "") -> "继承厂家默认设置"
        else -> "跟随中转声明；默认自动压缩"
    }
    fun set(connectionId: String, modelId: String, options: ContextOptions, source: String? = null) {
        require(options.manualContextWindow == null || options.manualContextWindow in ContextBudget.MIN_MANUAL_CONTEXT..ContextBudget.MAX_MANUAL_CONTEXT)
        require(options.compactionPercent in 50..95)
        val key = key(connectionId, modelId)
        check(preferences.edit().putInt("window_$key", options.manualContextWindow ?: 0)
            .putBoolean("automatic_$key", options.autoSummarize).putInt("threshold_$key", options.compactionPercent)
            .putString("source_$key", source).remove("inherit_$key").commit() &&
            contains(key) && read(key) == options) { "上下文设置保存失败" }
    }
    fun clear(connectionId: String, modelId: String) {
        val key = key(connectionId, modelId)
        val edit = preferences.edit().remove("window_$key").remove("automatic_$key").remove("threshold_$key").remove("source_$key")
        if (modelId.isNotEmpty()) edit.putBoolean("inherit_$key", true)
        check(edit.commit() && !contains(key)) { "上下文设置重置失败" }
    }
    private fun key(connectionId: String, modelId: String): String = MessageDigest.getInstance("SHA-256")
        .digest((connectionId.length.toString() + ":" + connectionId + modelId).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
