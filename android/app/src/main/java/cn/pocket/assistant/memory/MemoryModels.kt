package cn.pocket.assistant.memory

import java.util.Locale
import kotlin.math.exp

enum class MemoryKind(val id: String, val label: String) {
    PROFILE("profile", "资料"),
    PREFERENCE("preference", "偏好"),
    FACT("fact", "事实"),
    EVENT("event", "事件"),
    RULE("rule", "约定"),
    MOMENT("moment", "小事");

    companion object {
        fun fromId(id: String): MemoryKind = entries.firstOrNull { it.id == id } ?: FACT
    }
}

data class MemoryItem(
    val id: String,
    val kind: MemoryKind,
    val content: String,
    val grams: String = toGrams(content),
    val eventDate: String? = null,
    val importance: Int = 3, // 1-5
    val confidence: Float = 1.0f,
    val pinned: Boolean = false,
    val status: String = "active", // active, archived, pending
    val sourceConversation: String? = null,
    val sourceMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val lastUsedAt: Long? = null,
    val useCount: Int = 0,
    val expiresAt: Long? = null
)

data class DailyDigest(
    val day: String, // YYYY-MM-DD
    val summary: String,
    val mood: String? = null,
    val createdAt: Long = System.currentTimeMillis()
)

data class RelationshipState(
    val characterId: String,
    val closeness: Int = 20, // 0-100
    val stage: String = "初识", // 初识(<30), 熟悉(30-60), 亲近(60-85), 默契(>85)
    val nicknameForUser: String = "主人",
    val lastTalkAt: Long? = null,
    val streakDays: Int = 0,
    val notes: String = ""
) {
    companion object {
        fun calculateStage(closeness: Int): String = when {
            closeness >= 85 -> "默契"
            closeness >= 60 -> "亲近"
            closeness >= 30 -> "熟悉"
            else -> "初识"
        }
    }
}

/**
 * Pure function: Chinese 2-gram segmentation + English words & numbers.
 * e.g. "生椰拿铁 latte 100" -> "生椰 椰拿 拿铁 latte 100"
 */
fun toGrams(text: String): String {
    if (text.isBlank()) return ""
    val tokens = mutableListOf<String>()
    val sb = StringBuilder()

    fun flushLatin() {
        if (sb.isNotEmpty()) {
            tokens.add(sb.toString().lowercase(Locale.ROOT))
            sb.clear()
        }
    }

    var i = 0
    while (i < text.length) {
        val ch = text[i]
        val code = ch.code
        val isHan = code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF
        val isAlnum = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'

        if (isHan) {
            flushLatin()
            // 2-gram with next han character if available
            if (i + 1 < text.length) {
                val nextCh = text[i + 1]
                val nextCode = nextCh.code
                if (nextCode in 0x4E00..0x9FFF || nextCode in 0x3400..0x4DBF) {
                    tokens.add("$ch$nextCh")
                } else {
                    tokens.add(ch.toString())
                }
            } else {
                tokens.add(ch.toString())
            }
        } else if (isAlnum) {
            sb.append(ch)
        } else {
            flushLatin()
        }
        i++
    }
    flushLatin()
    return tokens.joinToString(" ")
}

/**
 * Pure function: Calculate Jaccard similarity between two gram strings.
 */
fun calculateJaccardSimilarity(grams1: String, grams2: String): Float {
    val set1 = grams1.split(" ").filter { it.isNotBlank() }.toSet()
    val set2 = grams2.split(" ").filter { it.isNotBlank() }.toSet()
    if (set1.isEmpty() && set2.isEmpty()) return 1.0f
    if (set1.isEmpty() || set2.isEmpty()) return 0.0f
    val intersection = set1.intersect(set2).size
    val union = set1.union(set2).size
    return intersection.toFloat() / union.toFloat()
}

/**
 * Pure function: Memory scoring formula from T40-03:
 * 分数 = 文本相关度 × 0.6 + 重要度/5 × 0.2 + 新近度 × 0.1 + 置顶 × 0.1
 */
fun calculateMemoryScore(queryGrams: String, item: MemoryItem, nowMs: Long = System.currentTimeMillis()): Float {
    val qSet = queryGrams.split(" ").filter { it.isNotBlank() }.toSet()
    val itemSet = item.grams.split(" ").filter { it.isNotBlank() }.toSet()
    val textRelevance = if (qSet.isEmpty() || itemSet.isEmpty()) 0.0f else {
        (qSet.intersect(itemSet).size.toFloat() / qSet.size.toFloat()).coerceAtMost(1.0f)
    }

    val importanceScore = (item.importance.coerceIn(1, 5) / 5.0f)

    val lastUsed = item.lastUsedAt ?: item.createdAt
    val daysSinceUsed = ((nowMs - lastUsed).coerceAtLeast(0) / (86400_000.0)).toFloat()
    val recencyScore = exp(-daysSinceUsed / 30.0f).coerceIn(0.0f, 1.0f)

    val pinnedScore = if (item.pinned) 1.0f else 0.0f

    return (textRelevance * 0.6f) + (importanceScore * 0.2f) + (recencyScore * 0.1f) + (pinnedScore * 0.1f)
}
