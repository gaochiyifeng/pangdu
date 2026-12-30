package cn.pocket.assistant

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale

/** Local personalization shared by the app, voice service and speech output. */
class PersonalizationPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("pangdu_preferences", Context.MODE_PRIVATE)
    init {
        if (!prefs.contains("display_name")) prefs.edit().putString("display_name", cleanName(prefs.getString("wake_name", DEFAULT_NAME).orEmpty())).apply()
        observe(prefs)
    }
    val revision: StateFlow<Long> get() = revisions

    // Migrate the visible name lazily; existing wake words keep their own key.
    var name: String
        get() = cleanName(prefs.getString("display_name", prefs.getString("wake_name", DEFAULT_NAME)).orEmpty())
        set(value) { prefs.edit().putString("display_name", cleanName(value)).apply() }

    var wakeName: String
        get() = cleanName(prefs.getString("wake_name", DEFAULT_NAME).orEmpty())
        set(value) { prefs.edit().putString("wake_name", cleanName(value)).apply() }

    var wakeAliases: List<String>
        get() = prefs.getString("wake_aliases", if (wakeName == DEFAULT_NAME) "胖都" else "").orEmpty().split('|').filter(String::isNotBlank)
        set(value) { prefs.edit().putString("wake_aliases", value.filter(String::isNotBlank).map(::cleanName).filter { it.length >= 2 }.distinct().take(5).joinToString("|")).apply() }

    /** Null selects the current system engine's default Chinese voice. */
    var ttsVoiceName: String?
        get() = prefs.getString("tts_voice_name", null)?.takeIf(String::isNotBlank)
        set(value) { prefs.edit().putString("tts_voice_name", value?.takeIf(String::isNotBlank)).apply() }

    var speechRate: Float
        get() = bounded(prefs.getFloat("tts_speech_rate", 1f), .6f, 1.6f)
        set(value) { prefs.edit().putFloat("tts_speech_rate", bounded(value, .6f, 1.6f)).apply() }

    var speechPitch: Float
        get() = bounded(prefs.getFloat("tts_speech_pitch", 1f), .7f, 1.5f)
        set(value) { prefs.edit().putFloat("tts_speech_pitch", bounded(value, .7f, 1.5f)).apply() }

    var accentHex: String
        get() = normalizeAccentHex(prefs.getString("accent_hex", DEFAULT_ACCENT_HEX).orEmpty()) ?: DEFAULT_ACCENT_HEX
        set(value) {
            val normalized = requireNotNull(normalizeAccentHex(value)) { "主题色需为六位 HEX，例如 #49286B。" }
            prefs.edit().putString("accent_hex", normalized).apply()
        }

    companion object {
        const val DEFAULT_NAME = "胖嘟"
        const val DEFAULT_ACCENT_HEX = "#49286B"
        val accentPresets = linkedMapOf("清华紫" to "#660874", "复旦紫" to "#5E3A87", "海蓝" to "#156FA1", "樱粉" to "#B64779")
        private val changes = MutableStateFlow(0L)
        private val revisions = changes.asStateFlow()
        private var observedPreferences: SharedPreferences? = null
        private val keys = setOf("display_name", "wake_name", "wake_aliases", "tts_voice_name", "tts_speech_rate", "tts_speech_pitch", "accent_hex")
        private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key in keys) changes.update { it + 1 }
        }
        @Synchronized private fun observe(prefs: SharedPreferences) {
            if (observedPreferences !== prefs) {
                observedPreferences?.unregisterOnSharedPreferenceChangeListener(listener)
                prefs.registerOnSharedPreferenceChangeListener(listener)
                observedPreferences = prefs
            }
        }
        private fun bounded(value: Float, low: Float, high: Float) = if (value.isFinite()) value.coerceIn(low, high) else 1f
        private fun cleanName(value: String) = value.filterNot(Char::isISOControl).trim().take(12).ifBlank { DEFAULT_NAME }
        fun normalizeAccentHex(value: String): String? {
            val hex = value.trim().removePrefix("#")
            return hex.takeIf { it.matches(Regex("[0-9A-Fa-f]{6}")) }?.let { "#${it.uppercase(Locale.ROOT)}" }
        }
    }
}
