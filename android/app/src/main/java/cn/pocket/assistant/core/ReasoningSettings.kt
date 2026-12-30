package cn.pocket.assistant.core

import org.json.JSONObject

/** Shared by the capability picker and the human-readable connection editor. */
object ReasoningSettings {
    val levels = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra")
    private val labels = mapOf("none" to "关闭", "minimal" to "最低", "low" to "低", "medium" to "中", "high" to "高", "xhigh" to "超高", "max" to "最高", "ultra" to "极致")
    private val token = Regex("[A-Za-z0-9_.:-]{1,64}")

    fun label(id: String): String = labels[id.lowercase()]?.let { "$it · $id" } ?: id

    fun optionLabel(id: String, wire: String): String =
        if (wire == id || wire == "level:$id") label(id) else "${label(id)} → $wire"

    fun sortedIds(ids: Collection<String>): List<String> = ids.sortedWith(
        compareBy<String> { levels.indexOf(it.lowercase()).takeIf { index -> index >= 0 } ?: Int.MAX_VALUE }
            .thenBy { it.lowercase() }.thenBy { it }
    )

    fun isValidId(id: String): Boolean = id.lowercase() != "auto" && token.matches(id)

    fun parseMapping(json: String): Map<String, String> {
        val obj = try { JSONObject(json) } catch (_: Exception) { throw IllegalArgumentException("推理映射需为 JSON 对象，可先点击恢复自动配置。") }
        require(obj.length() <= 32) { "最多配置 32 个推理档位。" }
        return obj.keys().asSequence().associateWith { id ->
            require(isValidId(id)) { "档位名称只能含字母、数字、点、冒号、横线或下划线，不能使用 auto。" }
            val wire = (obj.opt(id) as? String)?.trim()
            require(!wire.isNullOrBlank() && wire.length <= 128) { "每个档位的接口值都需填写 1 到 128 个字符的文本。" }
            wire
        }
    }

    fun defaultWire(protocol: Protocol, id: String): String = if (protocol == Protocol.GEMINI) "level:$id" else id

    /** Validate the same wire value at model selection and again before encoding a request. */
    internal fun wire(protocol: Protocol, raw: String?, maxOutputTokens: Int): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= 128 } ?: return null
        if (value.equals("auto", true) || value.any { it.isISOControl() }) return null
        if (value.startsWith("budget:", ignoreCase = true)) {
            val budget = value.substringAfter(':').toIntOrNull() ?: return null
            val valid = when (protocol) {
                Protocol.ANTHROPIC -> budget >= 1024 && budget < maxOutputTokens
                Protocol.GEMINI -> budget >= -1
                else -> false
            }
            return if (valid) "budget:$budget" else null
        }
        if (value.startsWith("level:", ignoreCase = true)) {
            val level = value.substringAfter(':')
            if (protocol != Protocol.GEMINI || !isValidId(level) || ':' in level) return null
            return "level:$level"
        }
        return value.takeUnless { protocol == Protocol.GEMINI }
    }

    /** Explicit opt-in template only: these levels are not claimed as detected model capabilities. */
    fun commonPreset(protocol: Protocol): Map<String, String> =
        listOf("low", "medium", "high").associateWith { defaultWire(protocol, it) }
}
