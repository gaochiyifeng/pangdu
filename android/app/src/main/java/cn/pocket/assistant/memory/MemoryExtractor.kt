package cn.pocket.assistant.memory

import org.json.JSONObject
import java.util.UUID

object MemoryExtractor {

    // Regex patterns for sensitive data filtration (T40-02)
    private val ID_CARD_REGEX = Regex("""\b[1-9]\d{5}(?:18|19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])\d{3}[\dXx]\b""")
    private val BANK_CARD_REGEX = Regex("""\b[1-9]\d{15,18}\b""")
    private val PHONE_REGEX = Regex("""\b1[3-9]\d{9}\b""")
    private val PASSWORD_KEYWORD_REGEX = Regex("""(?i)(?:密码|password|passwd|pin码|验证码|token|secret)(?:\s*是|\s*为|\s*[:：=])\s*\S+""")

    fun containsSensitiveInfo(text: String): Boolean {
        if (ID_CARD_REGEX.containsMatchIn(text)) return true
        if (BANK_CARD_REGEX.containsMatchIn(text)) return true
        if (PHONE_REGEX.containsMatchIn(text)) return true
        if (PASSWORD_KEYWORD_REGEX.containsMatchIn(text)) return true
        return false
    }

    data class ExtractedResult(
        val items: List<MemoryItem>,
        val replacedIds: List<String>,
        val closenessDelta: Int,
        val relationshipNote: String?
    )

    fun parseModelOutput(jsonText: String, conversationId: String? = null): ExtractedResult {
        val cleanJson = jsonText.trim().let {
            if (it.startsWith("```json")) it.removePrefix("```json").removeSuffix("```").trim()
            else if (it.startsWith("```")) it.removePrefix("```").removeSuffix("```").trim()
            else it
        }

        val root = try {
            JSONObject(cleanJson)
        } catch (e: Exception) {
            return ExtractedResult(emptyList(), emptyList(), 0, null)
        }

        val memArray = root.optJSONArray("memories")
        val items = mutableListOf<MemoryItem>()
        val replacedIds = mutableListOf<String>()

        if (memArray != null) {
            for (i in 0 until minOf(memArray.length(), 5)) {
                val obj = memArray.optJSONObject(i) ?: continue
                val content = obj.optString("content", "").trim()
                if (content.isBlank() || containsSensitiveInfo(content)) continue

                val kindStr = obj.optString("kind", "fact")
                val kind = MemoryKind.fromId(kindStr)
                val eventDate = obj.optString("event_date", "").takeIf { it.isNotBlank() && it != "null" }
                val importance = obj.optInt("importance", 3).coerceIn(1, 5)
                val replaces = obj.optString("replaces", "").takeIf { it.isNotBlank() && it != "null" }

                if (replaces != null) {
                    replacedIds.add(replaces)
                }

                val item = MemoryItem(
                    id = "mem_" + UUID.randomUUID().toString().replace("-", "").take(16),
                    kind = kind,
                    content = content,
                    eventDate = eventDate,
                    importance = importance,
                    confidence = 0.7f,
                    status = "active",
                    sourceConversation = conversationId
                )
                items.add(item)
            }
        }

        val relObj = root.optJSONObject("relationship")
        val closenessDelta = relObj?.optInt("closeness_delta", 0)?.coerceIn(-10, 10) ?: 0
        val note = relObj?.optString("note", "")?.takeIf { it.isNotBlank() }

        return ExtractedResult(items, replacedIds, closenessDelta, note)
    }

    /**
     * Deduplicates extracted candidate against existing active memory items.
     * Returns true if candidate is a duplicate (Jaccard >= 0.8).
     */
    fun isDuplicate(candidate: MemoryItem, existingItems: List<MemoryItem>): Pair<Boolean, MemoryItem?> {
        for (item in existingItems) {
            if (item.kind == candidate.kind) {
                val sim = calculateJaccardSimilarity(candidate.grams, item.grams)
                if (sim >= 0.8f) {
                    return Pair(true, item)
                }
            }
        }
        return Pair(false, null)
    }
}
