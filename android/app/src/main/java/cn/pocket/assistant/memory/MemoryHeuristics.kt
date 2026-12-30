package cn.pocket.assistant.memory

import java.util.UUID

/**
 * T40-02 (v0.012 子集): local, zero-cost extraction of explicitly stated facts and preferences.
 *
 * The plan's full version asks the model to return JSON, which costs an extra request per turn and can
 * silently mis-remember things. This pass only takes what the user literally said ("我叫…", "我喜欢…",
 * "记住…"), never guesses, never stores anything that looks like an ID / bank card / phone / password,
 * and drops anything that duplicates an existing memory.
 */
object MemoryHeuristics {

    private val NAME = Regex("""(?:我叫|我的名字是|叫我)\s*([\u4E00-\u9FA5A-Za-z0-9]{1,12})""")
    private val IDENTITY = Regex("""我是\s*([^，。！？\s]{1,20})""")
    private val PREFERENCE = Regex("""我(喜欢|爱|讨厌|不喜欢|习惯)\s*([^，。！？\s]{1,20})""")
    private val LOCATION = Regex("""我(?:住在|家在|老家在)\s*([^，。！？\s]{2,20})""")
    private val WORKPLACE = Regex("""我在\s*([^，。！？\s]{2,20})\s*(?:工作|上班)""")
    private val REMEMBER = Regex("""(?:请)?记住[：:，,\s]*([^。！？]{2,60})""")
    private val NEVER = Regex("""以后(?:都|一直)?(?:别|不要|不用)\s*([^。！？]{2,60})""")

    fun extract(text: String, conversationId: String? = null): List<MemoryItem> {
        val message = text.trim()
        if (message.length < 3 || message.length > 500) return emptyList()
        if (MemoryExtractor.containsSensitiveInfo(message)) return emptyList()

        val found = linkedMapOf<String, MemoryItem>()

        fun add(kind: MemoryKind, content: String, importance: Int) {
            val clean = content.trim().trimEnd('。', '，', ',', '!', '！', '？', '?')
            if (clean.length < 1 || clean.length > 60) return
            if (MemoryExtractor.containsSensitiveInfo(clean)) return
            val key = kind.id + ":" + clean
            if (found.containsKey(key)) return
            found[key] = MemoryItem(
                id = "mem_" + UUID.randomUUID().toString().replace("-", "").take(16),
                kind = kind,
                content = contentFor(kind, clean),
                importance = importance,
                confidence = 0.9f,
                status = "active",
                sourceConversation = conversationId
            )
        }

        NAME.find(message)?.let { add(MemoryKind.PROFILE, "用户的名字是${it.groupValues[1]}", 5) }
        PREFERENCE.find(message)?.let { match ->
            val verb = match.groupValues[1].let { if (it == "不喜欢") "不喜欢" else it }
            add(MemoryKind.PREFERENCE, "用户$verb${match.groupValues[2]}", 4)
        }
        LOCATION.find(message)?.let { add(MemoryKind.FACT, "用户住在${it.groupValues[1]}", 3) }
        WORKPLACE.find(message)?.let { add(MemoryKind.FACT, "用户在${it.groupValues[1]}工作", 3) }
        IDENTITY.find(message)?.let {
            val value = it.groupValues[1]
            if (!value.startsWith("不") && value != "谁") add(MemoryKind.PROFILE, "用户是$value", 3)
        }
        REMEMBER.find(message)?.let { add(MemoryKind.RULE, "用户要求：${it.groupValues[1]}", 4) }
        NEVER.find(message)?.let { add(MemoryKind.RULE, "用户要求：以后不要${it.groupValues[1]}", 4) }

        return found.values.toList()
    }

    private fun contentFor(kind: MemoryKind, clean: String): String = when {
        clean.startsWith("用户") -> clean
        kind == MemoryKind.RULE && clean.startsWith("记住") -> "用户要求：${clean.removePrefix("记住")}"
        else -> clean
    }

    /** Inserts only genuinely new items (Jaccard < 0.8 against same-kind active memories). */
    fun persist(db: MemoryDbHelper, items: List<MemoryItem>, existing: List<MemoryItem> = db.listActive(200)): Int {
        var inserted = 0
        for (item in items) {
            val (duplicate, matched) = MemoryExtractor.isDuplicate(item, existing)
            if (duplicate) {
                // Same fact restated: bump confidence instead of creating a near-duplicate row.
                matched?.let { db.insertOrUpdate(it.copy(confidence = 1.0f, updatedAt = System.currentTimeMillis())) }
                continue
            }
            db.insertOrUpdate(item)
            inserted++
        }
        return inserted
    }
}
