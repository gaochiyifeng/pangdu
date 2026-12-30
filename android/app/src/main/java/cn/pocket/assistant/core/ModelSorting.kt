package cn.pocket.assistant.core

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset

/** Orders models newest-first using upstream timestamps, embedded dates, and version generation. */
object ModelSorting {
    private val date8Regex = Regex("""(?<!\d)(202[0-9])[-_.]?(0[1-9]|1[0-2])[-_.]?(0[1-9]|[12][0-9]|3[01])(?!\d)""")
    private val date6Regex = Regex("""(?<!\d)(202[0-9])[-_.]?(0[1-9]|1[0-2])(?!\d)""")
    private val versionRegex = Regex("""(?:gpt|claude(?:-(?:opus|sonnet|haiku))?|gemini|deepseek[-_]?[vr]?|qwen|grok|glm|llama|kimi[-_]?k|minimax[-_]?m|doubao|o)[-_ ]?(\d{1,2})(?:[._-](\d{1,2}))?(?:[._-](\d{1,2}))?""")
    private val genericVerRegex = Regex("""(?<![a-z0-9])v?(\d{1,2})\.(\d{1,2})(?:\.(\d{1,2}))?(?![a-z0-9])""")
    private val nonChatRegex = Regex("""(?i)(?:embedding|embed-|whisper|tts-|dall-e|moderation|rerank|bge-|text-similarity|audio-transcribe|realtime-preview-audio)""")

    data class Rank(
        val pinned: Int,
        val chatBucket: Int,
        val generationScore: Int,
        val dateScore: Long,
        val tierScore: Int,
        val idLower: String
    ) : Comparable<Rank> {
        override fun compareTo(other: Rank): Int {
            // Descending for priority scores, ascending only as final tie-breaker
            if (pinned != other.pinned) return other.pinned.compareTo(pinned)
            if (chatBucket != other.chatBucket) return other.chatBucket.compareTo(chatBucket)
            if (generationScore != other.generationScore) return other.generationScore.compareTo(generationScore)
            if (dateScore != other.dateScore) return other.dateScore.compareTo(dateScore)
            if (tierScore != other.tierScore) return other.tierScore.compareTo(tierScore)
            return other.idLower.compareTo(idLower)
        }
    }

    fun sortNewestFirst(models: List<ModelInfo>, selectedId: String = ""): List<ModelInfo> =
        models.distinctBy { it.id }.sortedWith(compareBy { rank(it, selectedId) })

    internal fun rank(model: ModelInfo, selectedId: String = ""): Rank {
        val id = model.id.lowercase()
        val label = (model.id + " " + model.name).lowercase()
        val pinned = if (selectedId.isNotEmpty() && model.id == selectedId) 1 else 0
        val chatBucket = when {
            nonChatRegex.containsMatchIn(id) -> 0
            "deprecated" in label || "legacy" in label -> 1
            else -> 2
        }
        val dateScore = extractDateScore(model, id)
        val genScore = extractGenerationScore(label)
        val tierScore = extractTierScore(label)
        return Rank(pinned, chatBucket, genScore, dateScore, tierScore, id)
    }

    private fun extractDateScore(model: ModelInfo, idLower: String): Long {
        // 1. Explicit YYYYMMDD or YYYY-MM-DD inside model ID
        date8Regex.find(idLower)?.let { m ->
            val y = m.groupValues[1].toLong()
            val mo = m.groupValues[2].toLong()
            val d = m.groupValues[3].toLong()
            return y * 10000L + mo * 100L + d
        }
        date6Regex.find(idLower)?.let { m ->
            val y = m.groupValues[1].toLong()
            val mo = m.groupValues[2].toLong()
            return y * 10000L + mo * 100L
        }
        // 2. Upstream "created" epoch seconds in stored metadata JSON
        if (model.metadata.isNotBlank()) {
            val created = runCatching {
                val obj = JSONObject(model.metadata)
                obj.optLong("created", 0L).takeIf { it in 1_577_836_800L..4_102_444_800L } // 2020..2100
            }.getOrNull()
            if (created != null) {
                val dt = Instant.ofEpochSecond(created).atOffset(ZoneOffset.UTC)
                return dt.year * 10000L + dt.monthValue * 100L + dt.dayOfMonth
            }
        }
        return 0L
    }

    private fun extractGenerationScore(text: String): Int {
        // Normalize major frontier generations onto a unified recency scale (higher = newer)
        var best = 0
        val familyBonus = when {
            "gpt-5" in text || "codex" in text -> 500
            "claude-opus-4" in text || "claude-sonnet-4" in text || "claude-haiku-4" in text || "claude-4" in text -> 500
            "gemini-3" in text -> 520
            "gemini-2.5" in text -> 480
            "o4" in text -> 490
            "o3" in text -> 450
            "grok-4" in text -> 500
            "deepseek-r2" in text || "deepseek-v3.2" in text || "deepseek-v3-2" in text -> 490
            "qwen3" in text || "qwen-3" in text -> 470
            "glm-5" in text || "kimi-k2" in text -> 470
            "gpt-4.5" in text || "gpt-4.1" in text -> 440
            "claude-3-7" in text || "claude-3.7" in text -> 430
            "claude-3-5" in text || "claude-3.5" in text -> 400
            "deepseek-v3" in text || "deepseek-r1" in text -> 420
            "gpt-4o" in text -> 390
            "gemini-2.0" in text || "gemini-2-" in text -> 390
            "gpt-4" in text -> 320
            "claude-3" in text -> 310
            "gemini-1.5" in text -> 300
            "gpt-3.5" in text -> 150
            else -> 200
        }
        best = maxOf(best, familyBonus)

        versionRegex.findAll(text).forEach { m ->
            val major = m.groupValues[1].toIntOrNull() ?: 0
            val minor = m.groupValues[2].toIntOrNull() ?: 0
            val patch = m.groupValues[3].toIntOrNull() ?: 0
            if (major in 1..20 && minor <= 20) {
                val verScore = familyBonus + major * 10 + minor * 4 + patch
                if (verScore > best) best = verScore
            }
        }
        if (best == familyBonus) {
            genericVerRegex.find(text)?.let { m ->
                val major = m.groupValues[1].toIntOrNull() ?: 0
                val minor = m.groupValues[2].toIntOrNull() ?: 0
                if (major in 1..20 && minor <= 20) {
                    best = familyBonus + major * 10 + minor * 4
                }
            }
        }
        if ("latest" in text || "auto" in text) best += 8
        if ("preview" in text || "exp" in text) best += 3
        return best
    }

    private fun extractTierScore(text: String): Int = when {
        "ultra" in text || "max" in text || "opus" in text -> 50
        "codex" in text || "pro" in text || "thinking" in text -> 40
        "sonnet" in text || "plus" in text || "high" in text -> 30
        "flash" in text || "mini" in text || "haiku" in text || "fast" in text -> 20
        "nano" in text || "lite" in text -> 10
        else -> 25
    }
}
