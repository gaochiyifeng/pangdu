package cn.pocket.assistant.pet

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import cn.pocket.assistant.BuildConfig
import cn.pocket.assistant.R
import kotlinx.coroutines.flow.MutableStateFlow

class PetPreferences(context: Context) {
    private val appContext = context.applicationContext
    val storage = appContext.getSharedPreferences("pangdu_pet_v1", Context.MODE_PRIVATE)

    private fun bump() {
        revision.value = revision.value + 1
    }

    /** T20-01 / T20-08: Selected character ID (open-source edition uses "dog" exclusively). */
    var characterId: String
        get() = storage.getString("character_id", "dog")?.takeIf { it in VALID_CHARACTERS } ?: "dog"
        set(value) {
            val normalized = if (value in VALID_CHARACTERS) value else "dog"
            storage.edit().putString("character_id", normalized).apply()
            if (launcherFollowsCharacter) syncLauncherAlias(normalized)
            bump()
        }

    /** T20-11: Launcher icon follows selected character. */
    var launcherFollowsCharacter: Boolean
        get() = storage.getBoolean("launcher_follows_character", false)
        set(value) {
            storage.edit().putBoolean("launcher_follows_character", value).apply()
            syncLauncherAlias(if (value) characterId else "default")
            bump()
        }

    private fun syncLauncherAlias(active: String) {
        runCatching {
            val pm = appContext.packageManager
            val pkg = appContext.packageName
            val dogAlias = ComponentName(pkg, "cn.pocket.assistant.LauncherDog")
            val sisterAlias = ComponentName(pkg, "cn.pocket.assistant.LauncherSister")
            when (if (BuildConfig.DOG_ONLY && active == "sister") "dog" else active) {
                "dog" -> {
                    pm.setComponentEnabledSetting(dogAlias, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
                    pm.setComponentEnabledSetting(sisterAlias, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                }
                "sister" -> {
                    pm.setComponentEnabledSetting(sisterAlias, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
                    pm.setComponentEnabledSetting(dogAlias, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                }
                else -> {
                    pm.setComponentEnabledSetting(dogAlias, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                    pm.setComponentEnabledSetting(sisterAlias, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                }
            }
        }
    }

    /** T20-12: Keep pet visible and working next to preview during tasks by default. */
    var hideDuringTask: Boolean
        get() = storage.getBoolean("hide_during_task", false)
        set(value) { storage.edit().putBoolean("hide_during_task", value).apply(); bump() }

    /** T20-07: Allow passing foreground app category to pet thought engine. */
    var shareAppCategoryInThoughts: Boolean
        get() = storage.getBoolean("share_app_category_thoughts", true)
        set(value) { storage.edit().putBoolean("share_app_category_thoughts", value).apply() }

    /** T70-01: Global reduce motion setting. */
    var reduceMotion: Boolean
        get() = storage.getBoolean("reduce_motion", false)
        set(value) { storage.edit().putBoolean("reduce_motion", value).apply(); bump() }

    /** T70-01: Theme mode: "system" (跟随系统), "light" (浅色), "dark" (深色). */
    var themeMode: String
        get() = storage.getString("theme_mode", "system")?.takeIf { it in setOf("system", "light", "dark") } ?: "system"
        set(value) { storage.edit().putString("theme_mode", value).apply(); bump() }

    /** T70-02: First-run 3-step onboarding completion flag. */
    var onboardingDone: Boolean
        get() = storage.getBoolean("onboarding_v0012_done", false)
        set(value) { storage.edit().putBoolean("onboarding_v0012_done", value).apply(); bump() }

    var autonomous: Boolean
        get() = storage.getBoolean("autonomous", true)
        set(value) { storage.edit().putBoolean("autonomous", value).apply(); bump() }
    var activity: Int
        get() = storage.getInt("activity", 50).coerceIn(0, 100)
        set(value) { storage.edit().putInt("activity", value.coerceIn(0, 100)).apply() }
    var speed: Float
        get() = storage.getFloat("speed", 1f).let { if (it.isFinite()) it.coerceIn(.25f, 2f) else 1f }
        set(value) { storage.edit().putFloat("speed", if (value.isFinite()) value.coerceIn(.25f, 2f) else 1f).apply() }
    var actionSeconds: Int
        get() = storage.getInt("action_seconds", 8).coerceIn(2, 30)
        set(value) { storage.edit().putInt("action_seconds", value.coerceIn(2, 30)).apply() }
    var intervalSeconds: Int
        get() = storage.getInt("interval_seconds", 4).coerceIn(1, 60)
        set(value) { storage.edit().putInt("interval_seconds", value.coerceIn(1, 60)).apply() }
    var quietEnabled: Boolean
        get() = storage.getBoolean("quiet_enabled", false)
        set(value) { storage.edit().putBoolean("quiet_enabled", value).apply() }
    var quietStartHour: Int
        get() = storage.getInt("quiet_start", 23).coerceIn(0, 23)
        set(value) { storage.edit().putInt("quiet_start", value.coerceIn(0, 23)).apply() }
    var quietEndHour: Int
        get() = storage.getInt("quiet_end", 7).coerceIn(0, 23)
        set(value) { storage.edit().putInt("quiet_end", value.coerceIn(0, 23)).apply() }
    fun quietNow(): Boolean = PetQuietHours.contains(quietEnabled, quietStartHour, quietEndHour, java.time.LocalTime.now().hour)
    fun pacing() = PetPacing(activity / 100f, actionSeconds.toFloat(), intervalSeconds.toFloat())
    var sizeDp: Int
        get() = storage.getInt("size", 200).coerceIn(100, 360)
        set(value) { storage.edit().putInt("size", value.coerceIn(100, 360)).apply() }
    var visualMode: String
        get() = storage.getString("visual_mode", "illustrated").orEmpty()
        set(value) { storage.edit().putString("visual_mode", if (value == "glb") "glb" else "illustrated").apply(); bump() }
    var surfaceMode: String
        get() = storage.getString("surface_mode", "overlay").orEmpty()
        set(value) { storage.edit().putString("surface_mode", if (value == "wallpaper") "wallpaper" else "overlay").apply(); bump() }
    var restX: Float
        get() = storage.getFloat("rest_x", .72f).coerceIn(0f, 1f)
        set(value) { storage.edit().putFloat("rest_x", value.coerceIn(0f, 1f)).apply() }
    var restY: Float
        get() = storage.getFloat("rest_y", .82f).coerceIn(0f, 1f)
        set(value) { storage.edit().putFloat("rest_y", value.coerceIn(0f, 1f)).apply() }
    var roamRange: Float
        get() = storage.getFloat("roam_range", .4f).coerceIn(0f, 1f)
        set(value) { storage.edit().putFloat("roam_range", value.coerceIn(0f, 1f)).apply() }
    var useCustom: Boolean
        get() = storage.getBoolean("custom", false)
        set(value) { storage.edit().putBoolean("custom", value).apply() }
    var modelName: String
        get() = storage.getString("model_name", "内置 3D 胖嘟").orEmpty()
        set(value) { storage.edit().putString("model_name", value.take(120)).apply() }
    var generationStatus: String
        get() = storage.getString("generation_status", "尚未创建生成任务").orEmpty()
        set(value) { storage.edit().putString("generation_status", value.take(500)).apply() }
    var generationTask: String
        get() = storage.getString("generation_task", "").orEmpty()
        set(value) { storage.edit().putString("generation_task", value).apply() }

    companion object {
        val VALID_CHARACTERS: Set<String>
            get() = setOf("dog")
        val revision = MutableStateFlow(0)

        fun avatarResId(characterId: String): Int {
            if (BuildConfig.DOG_ONLY) return R.drawable.avatar_dog
            return when (characterId) {
                "dog" -> R.drawable.avatar_dog
                "classic" -> R.drawable.avatar_dog
                else -> R.drawable.avatar_dog
            }
        }

        fun characterName(characterId: String): String = "胖嘟狗"

        fun characterSubtitle(characterId: String): String = "元气萌犬 · 随时待命"
    }
}
