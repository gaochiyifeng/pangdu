package cn.pocket.assistant.memory

object MemoryNightlyOrganizer {

    data class OrganizeResult(
        val mergedCount: Int,
        val archivedCount: Int,
        val newPreferences: List<MemoryItem>
    )

    fun evaluateOrganization(
        activeItems: List<MemoryItem>,
        nowMs: Long = System.currentTimeMillis()
    ): Pair<OrganizeResult, List<MemoryItem>> {
        var merged = 0
        var archived = 0
        val remaining = mutableListOf<MemoryItem>()
        val newPrefs = mutableListOf<MemoryItem>()

        // 1. Check expiration and cooldown
        val ninetyDaysMs = 90L * 24 * 3600 * 1000

        for (item in activeItems) {
            val isExpired = item.expiresAt != null && item.expiresAt <= nowMs
            val lastUsed = item.lastUsedAt ?: item.createdAt
            val isCooledDown = !item.pinned && item.importance <= 2 && (nowMs - lastUsed) > ninetyDaysMs

            if (isExpired || isCooledDown) {
                archived++
                remaining.add(item.copy(status = "archived", updatedAt = nowMs))
            } else {
                remaining.add(item)
            }
        }

        // 2. Event frequency check: if 3 or more event items share significant keywords, suggest/create a preference
        val eventItems = remaining.filter { it.kind == MemoryKind.EVENT && it.status == "active" }
        val keywordGroups = mutableMapOf<String, MutableList<MemoryItem>>()
        for (ev in eventItems) {
            val words = ev.grams.split(" ").filter { it.length >= 2 }
            for (w in words) {
                keywordGroups.getOrPut(w) { mutableListOf() }.add(ev)
            }
        }

        val elevatedWords = mutableSetOf<String>()
        for ((word, evList) in keywordGroups) {
            if (evList.size >= 3 && word !in elevatedWords) {
                elevatedWords.add(word)
                val sampleContent = evList.first().content
                val newPref = MemoryItem(
                    id = "mem_pref_" + sampleContent.hashCode().toString().replace("-", ""),
                    kind = MemoryKind.PREFERENCE,
                    content = "主人经常：$sampleContent",
                    importance = 3,
                    confidence = 0.8f,
                    status = "active",
                    createdAt = nowMs,
                    updatedAt = nowMs
                )
                newPrefs.add(newPref)
            }
        }

        return Pair(OrganizeResult(merged, archived, newPrefs), remaining + newPrefs)
    }
}
