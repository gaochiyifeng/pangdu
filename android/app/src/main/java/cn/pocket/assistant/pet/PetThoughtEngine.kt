package cn.pocket.assistant.pet

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * T20-07: Pet Thought Layer ("想法层：偶尔自己说点什么").
 * - Rate-limited: at most once every 20 minutes, max 30 times per day.
 * - Silent when screen is off, in quiet hours, or battery < 20% (except low-battery alert itself).
 * - Deduplicates lines within 24 hours.
 * - Parses model JSON {"intent": "sleep|look|walk|happy|chat|none", "line": "..."} or falls back to assets/pets/lines.json.
 */
class PetThoughtEngine(
    private val minIntervalMs: Long = 20 * 60 * 1000L,
    private val maxDailyCount: Int = 30
) {
    data class ThoughtInput(
        val time: String,
        val weekday: String,
        val battery: Int,
        val charging: Boolean,
        val mood: Int,
        val energy: Int,
        val recentTask: String = "",
        val appCategory: String = "",
        val memory: List<String> = emptyList()
    ) {
        fun toJson(includeAppCategory: Boolean = true): JSONObject = JSONObject().apply {
            put("time", time)
            put("weekday", weekday)
            put("battery", battery)
            put("charging", charging)
            put("mood", mood)
            put("energy", energy)
            if (recentTask.isNotBlank()) put("recent_task", recentTask)
            if (includeAppCategory && appCategory.isNotBlank()) put("app_category", appCategory)
            put("memory", JSONArray(memory.take(3)))
        }
    }

    data class ThoughtResult(
        val intent: String,
        val line: String
    )

    private var lastThoughtAtMs: Long = 0L
    private var currentDay: String = ""
    private var dailyCount: Int = 0
    private val recentLines = linkedMapOf<String, Long>() // line -> timestampMs

    fun canThink(
        nowMs: Long,
        dayKey: String,
        screenOn: Boolean,
        quietHours: Boolean,
        batteryPercent: Int
    ): Boolean {
        if (!screenOn || quietHours || batteryPercent < 20) return false
        if (dayKey != currentDay) {
            currentDay = dayKey
            dailyCount = 0
        }
        if (dailyCount >= maxDailyCount) return false
        if (lastThoughtAtMs > 0L && nowMs - lastThoughtAtMs < minIntervalMs) return false
        return true
    }

    fun recordThought(line: String, nowMs: Long, dayKey: String) {
        if (dayKey != currentDay) {
            currentDay = dayKey
            dailyCount = 0
        }
        lastThoughtAtMs = nowMs
        dailyCount++
        val cutoff = nowMs - 24 * 3600 * 1000L
        recentLines.entries.removeAll { it.value < cutoff }
        if (line.isNotBlank()) {
            recentLines[line] = nowMs
        }
    }

    fun isDuplicateWithin24h(line: String, nowMs: Long): Boolean {
        val prev = recentLines[line] ?: return false
        return nowMs - prev < 24 * 3600 * 1000L
    }

    fun todayCount(dayKey: String): Int = if (dayKey == currentDay) dailyCount else 0

    companion object {
        val VALID_INTENTS = setOf("sleep", "look", "walk", "happy", "chat", "none")

        fun buildSystemPrompt(characterName: String, personality: String): String =
            """你是桌宠$characterName，性格：$personality。根据输入，用 JSON 回复 {"intent": "sleep|look|walk|happy|chat|none", "line": "不超过 18 个字的台词，可以为空"}。不要提建议、不要推销、不要问隐私。"""

        fun parseModelOutput(raw: String): ThoughtResult? = runCatching {
            val trimmed = raw.trim()
            val start = trimmed.indexOf('{')
            val end = trimmed.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            val obj = JSONObject(trimmed.substring(start, end + 1))
            val intent = obj.optString("intent", "none").lowercase().let {
                if (it in VALID_INTENTS) it else "none"
            }
            val line = obj.optString("line", "").trim().take(24)
            ThoughtResult(intent, line)
        }.getOrNull()

        fun pickFallbackLine(
            linesJson: String,
            characterId: String,
            category: String,
            exclude: Set<String> = emptySet()
        ): String {
            return runCatching {
                val root = JSONObject(linesJson)
                val charKey = if (characterId == "dog") "dog" else "sister"
                val charObj = root.optJSONObject(charKey) ?: return defaultLine(characterId, category)
                val arr = charObj.optJSONArray(category) ?: charObj.optJSONArray("idle") ?: return defaultLine(characterId, category)
                val candidates = (0 until arr.length()).map { arr.getString(it) }.filter { it.isNotBlank() }
                if (candidates.isEmpty()) return defaultLine(characterId, category)
                candidates.firstOrNull { it !in exclude } ?: candidates.first()
            }.getOrElse { defaultLine(characterId, category) }
        }

        fun loadBundledLinesJson(context: Context): String = runCatching {
            context.assets.open("pets/lines.json").bufferedReader().use { it.readText() }
        }.getOrDefault("{}")

        private fun defaultLine(characterId: String, category: String): String =
            if (characterId == "dog") {
                when (category) {
                    "morning" -> "早安汪！今天也充满干劲！"
                    "low_battery" -> "我也快没电了汪…"
                    "parcel" -> "嗅到快递的味道啦汪！"
                    else -> "随时待命，陪着主人汪！"
                }
            } else {
                when (category) {
                    "morning" -> "早上好，新的一天开始啦。"
                    "low_battery" -> "我也快没电了…快充个电吧。"
                    "parcel" -> "你有快递待取，别忘啦。"
                    else -> "我在桌面陪着你呢。"
                }
            }
    }
}
