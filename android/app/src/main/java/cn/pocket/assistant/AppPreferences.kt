package cn.pocket.assistant

import android.content.Context

class AppPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("pangdu_preferences", Context.MODE_PRIVATE)
    var dark: Boolean
        get() = prefs.getBoolean("dark", false)
        set(v) { prefs.edit().putBoolean("dark", v).apply() }
    var speakResults: Boolean
        get() = prefs.getBoolean("auto_read_replies", false)
        set(v) { prefs.edit().putBoolean("auto_read_replies", v).apply() }
    var voiceInterruption: Boolean
        get() = prefs.getBoolean("voice_interruption", true)
        set(v) { prefs.edit().putBoolean("voice_interruption", v).apply() }
    /** Zero means the user stops the task or the model finishes it; no fixed round cutoff. */
    var taskTimeLimitMinutes: Int
        get() = prefs.getInt("task_time_limit_minutes", 0)
        set(v) { prefs.edit().putInt("task_time_limit_minutes", v.coerceIn(0, 180)).apply() }
    fun reasoning(connection: String, model: String) = prefs.getString("effort::$connection::$model", "auto") ?: "auto"
    fun setReasoning(connection: String, model: String, value: String) { prefs.edit().putString("effort::$connection::$model", value).apply() }
    var autoSendVoice: Boolean
        get() = prefs.getBoolean("auto_send_voice", true)
        set(v) { prefs.edit().putBoolean("auto_send_voice", v).apply() }
    var toolsEnabled: Boolean
        get() = prefs.getBoolean("phone_tools", false)
        set(v) { prefs.edit().putBoolean("phone_tools", v).apply() }
    var wakeName: String
        get() = prefs.getString("wake_name", "胖嘟") ?: "胖嘟"
        set(v) { prefs.edit().putString("wake_name", v.trim().take(12).ifBlank { "胖嘟" }).apply() }
    fun visionConfirmed(connection: String, model: String) = prefs.getStringSet("vision_models", emptySet()).orEmpty().contains("$connection::$model")
    fun setVisionConfirmed(connection: String, model: String, value: Boolean) {
        val set = prefs.getStringSet("vision_models", emptySet()).orEmpty().toMutableSet()
        if (value) set.add("$connection::$model") else set.remove("$connection::$model")
        prefs.edit().putStringSet("vision_models", set).apply()
    }
}
