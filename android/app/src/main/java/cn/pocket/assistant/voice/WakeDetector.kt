package cn.pocket.assistant.voice

/** Only complete recognizer segments enter this detector, so partial hypotheses cannot double-count. */
class WakeDetector(private val name: () -> String, private val windowMs: Long = 5000, private val aliases: () -> List<String> = { emptyList() }) {
    private var firstAt: Long? = null
    fun reset() { firstAt = null }
    fun accept(text: String, now: Long): String? {
        val clean = normalize(text)
        val tokens = (listOf(name().ifBlank { "胖嘟" }) + aliases()).map(::normalize).filter(String::isNotBlank).distinct().sortedByDescending(String::length)
        val matches = Regex(tokens.joinToString("|") { Regex.escape(it) }, RegexOption.IGNORE_CASE).findAll(clean).toList()
        if (matches.isEmpty()) return null
        val previous = firstAt
        if (matches.size >= 2 || (previous != null && now - previous in 0..windowMs)) {
            firstAt = null
            return clean.substring(matches.last().range.last + 1)
        }
        firstAt = now
        return null
    }
    private fun normalize(text: String) = text.replace(Regex("[\\s，。！？、,.!?]"), "")
}
