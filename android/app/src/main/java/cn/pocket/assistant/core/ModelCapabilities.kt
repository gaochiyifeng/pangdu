package cn.pocket.assistant.core

import org.json.JSONArray
import org.json.JSONObject

data class ReasoningOption(val id: String, val label: String, val source: String)

data class ModelCapabilities(
    /** null means the model list did not declare this capability. It is not a positive result. */
    val imageInput: Boolean?,
    val toolUse: Boolean?,
    val reasoningOptions: List<ReasoningOption>,
    val effortMapping: Map<String, String>,
    val summary: String,
    val thinkingModes: List<String> = emptyList(),
    val thinkingSource: String = "上游未声明"
)

/** A connection can add merchant mappings, but explicit denials always win. */
object ModelCapabilitiesResolver {
    private val imageKeys = listOf("image_input", "imageInput", "vision", "supports_vision", "supportsVision",
        "supports_image_input", "supportsImageInput", "images")
    private val toolKeys = listOf("tool_use", "toolUse", "tool_calling", "toolCalling", "function_calling",
        "functionCalling", "supports_tools", "supportsTools", "supports_tool_calling", "supportsToolCalling", "tools")
    private val reasoningKeys = listOf("reasoning", "supports_reasoning", "supportsReasoning", "effort",
        "reasoning_effort", "reasoningEffort", "supports_reasoning_effort", "supportsReasoningEffort")
    private val effortKeys = listOf("supported_reasoning_efforts", "supportedReasoningEfforts", "reasoning_efforts",
        "reasoningEfforts", "reasoning_levels", "reasoningLevels", "supported_reasoning_levels", "supportedReasoningLevels")
    private val thinkingKeys = listOf("thinking", "supports_thinking", "supportsThinking")
    private val thinkingLevels = listOf("thinking_levels", "thinkingLevels", "supported_thinking_levels", "supportedThinkingLevels")
    private val thinkingBudgets = listOf("thinking_budgets", "thinkingBudgets", "supported_thinking_budgets", "supportedThinkingBudgets")
    private val nestedLists = listOf("efforts", "levels", "supported_efforts", "supportedEfforts", "supported_levels", "supportedLevels", "values", "enum")
    private val containers = listOf("capabilities", "supported_features", "supportedFeatures")
    private val inputKeys = listOf("input_modalities", "inputModalities")
    private val configKeys = listOf("thinking_config", "thinkingConfig")

    // Keep the catalogue projection in lockstep with the fields consumed below.
    internal val catalogKeys = (imageKeys + toolKeys + reasoningKeys + effortKeys + thinkingKeys + thinkingLevels +
        thinkingBudgets + containers + inputKeys + configKeys + listOf("metadata", "output_modalities", "modalities", "architecture")).toSet()

    fun resolve(connection: Connection, model: ModelInfo?): ModelCapabilities {
        val root = model?.metadata?.takeIf { it.length <= MAX_METADATA_CHARS }
            ?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        val objects = listOfNotNull(root, root.optJSONObject("metadata")).flatMap { obj ->
            listOf(obj) + containers.mapNotNull { obj.optJSONObject(it) }
        }
        val imageFlags = objects.mapNotNull { boolean(it, imageKeys) }.toMutableList()
        for (obj in objects) {
            val modalities = inputKeys.mapNotNull { obj.optJSONArray(it) } +
                inputKeys.mapNotNull { obj.optJSONObject("architecture")?.optJSONArray(it) } +
                listOfNotNull(obj.optJSONObject("modalities")?.optJSONArray("input"))
            for (array in modalities) {
                val values = (0 until array.length()).mapNotNull { array.opt(it) as? String }.filter { it.isNotBlank() }
                if (values.isNotEmpty()) imageFlags += values.any { it.lowercase() in setOf("image", "images", "vision") }
            }
        }
        val vision = imageFlags.knownBoolean()
        val tools = objects.mapNotNull { boolean(it, toolKeys) }.knownBoolean()
        val thinkingDisabled = objects.any { boolean(it, thinkingKeys) == false }
        val types = objects.mapNotNull { it.optJSONObject("thinking")?.opt("types") }
        val thinkingDeclared = connection.protocol == Protocol.ANTHROPIC && (types.isNotEmpty() || thinkingDisabled)
        val modes = when {
            connection.protocol != Protocol.ANTHROPIC -> emptyList()
            !thinkingDeclared -> ReasoningProfiles.thinkingModes(model?.id)
            else -> AnthropicThinking.modes.filter { mode ->
                val supported = types.mapNotNull { type ->
                    when (type) {
                        is JSONObject -> flag(type.opt(mode))
                        is JSONArray -> true.takeIf { (0 until type.length()).any { type.opt(it) == mode } }
                        else -> null
                    }
                }.knownBoolean()
                supported == true && (!thinkingDisabled || mode == "disabled")
            }
        }
        val thinkingSource = when {
            thinkingDeclared -> "上游声明"
            modes.isNotEmpty() -> "官方模型配置"
            else -> "上游未声明"
        }

        val gemini = connection.protocol == Protocol.GEMINI
        val catalog = EffortCatalog(gemini)
        objects.forEach { catalog.read(it) }
        val disabled = catalog.disabled || objects.any { boolean(it, reasoningKeys) == false } || (gemini && thinkingDisabled)
        val mappings = linkedMapOf<String, String>()
        val sources = linkedMapOf<String, String>()
        val maxTokens = minOf(connection.maxOutputTokens, model?.outputTokenLimit?.takeIf { it > 0 } ?: Int.MAX_VALUE,
            ModelContextLimits.read(root).output ?: Int.MAX_VALUE)
        fun add(id: String, raw: String, source: String) {
            if (disabled || !ReasoningSettings.isValidId(id)) return
            val wire = ReasoningSettings.wire(connection.protocol, raw, maxTokens) ?: return
            if (id.lowercase() in catalog.denied || wire.lowercase().removePrefix("level:") in catalog.denied) return
            if (connection.protocol == Protocol.ANTHROPIC && wire.startsWith("budget:") &&
                (thinkingDeclared || modes.isNotEmpty()) && "enabled" !in modes) return
            mappings[id] = wire
            sources[id] = source
        }
        if (!catalog.declared) {
            ReasoningProfiles.efforts(connection.protocol, model?.id).forEach { add(it, it, "官方模型配置") }
        }
        catalog.values.forEach { (id, wire) -> add(id, wire, "上游声明") }
        connection.effortMapping.forEach { (id, wire) ->
            // Never substitute the default for a malformed or explicitly denied override.
            mappings.remove(id)
            add(id, wire, "连接配置")
        }

        val sortedMapping = ReasoningSettings.sortedIds(mappings.keys).associateWith { mappings.getValue(it) }
        val options = listOf(ReasoningOption("auto", "自动", "由上游决定，不额外发送推理参数")) + sortedMapping.map { (id, wire) ->
            ReasoningOption(id, ReasoningSettings.optionLabel(id, wire), sources.getValue(id))
        }
        val summary = listOf(
            "图片输入：" + supportLabel(vision),
            "工具调用：" + supportLabel(tools),
            when {
                disabled -> "推理档位：上游声明不支持"
                mappings.isEmpty() -> "推理档位：未提供，可按商家文档配置"
                else -> "推理档位：${mappings.size} 个，按强度从低到高排列"
            }
        ).joinToString(" · ")
        return ModelCapabilities(vision, tools, options, sortedMapping, summary, modes, thinkingSource)
    }

    private class EffortCatalog(private val gemini: Boolean) {
        var declared = false
        var disabled = false
        val values = linkedMapOf<String, String>()
        val denied = mutableSetOf<String>()

        fun read(obj: JSONObject) {
            effortKeys.forEach { readList(obj, it) }
            obj.optJSONObject("reasoning")?.let { reasoning ->
                nestedLists.forEach { readList(reasoning, it) }
                readEffort(reasoning, "effort")
            }
            listOf("effort", "reasoning_effort", "reasoningEffort").forEach { readEffort(obj, it) }
            if (gemini) {
                val configs = listOfNotNull(obj, obj.optJSONObject("thinking")) + configKeys.mapNotNull { obj.optJSONObject(it) }
                for (config in configs) {
                    thinkingLevels.forEach { readList(config, it) }
                    thinkingBudgets.forEach { readList(config, it, budgets = true) }
                    if (config !== obj) {
                        listOf("levels", "supported_levels", "supportedLevels").forEach { readList(config, it) }
                        readList(config, "budgets", budgets = true)
                    }
                }
            }
        }

        private fun readEffort(obj: JSONObject, key: String) {
            if (flag(obj.opt(key)) == false) disabled = true
            when (val effort = obj.opt(key)) {
                is JSONArray -> readList(obj, key)
                is JSONObject -> {
                    declared = true
                    if (flag(effort) == false) return
                    nestedLists.forEach { readList(effort, it) }
                    // Anthropic also represents each named effort as {supported: boolean}.
                    for (name in effort.keys()) {
                        if (name in nestedLists || name in setOf("supported", "default", "type", "enabled")) continue
                        flag(effort.opt(name))?.let { add(name, it) }
                    }
                }
            }
        }

        private fun readList(obj: JSONObject, key: String, budgets: Boolean = false) {
            if (!obj.has(key)) return
            declared = true
            if (flag(obj.opt(key)) == false) disabled = true
            when (val list = obj.opt(key)) {
                is JSONArray -> for (index in 0 until list.length()) {
                    val item = list.opt(index)
                    if (budgets) {
                        val budget = when (item) {
                            is Int, is Long, is String -> item.toString().toIntOrNull()
                            else -> null
                        }
                        if (budget != null) add("budget:$budget", true)
                    } else when (item) {
                        is String -> add(item, true)
                        is JSONObject -> {
                            val token = (item.opt("value") ?: item.opt("id") ?: item.opt("level") ?: item.opt("effort")) as? String
                            if (token != null) add(token, flag(item) != false, item.opt("id") as? String)
                        }
                    }
                }
                is JSONObject -> if (!budgets) {
                    for (name in list.keys()) {
                        if (name != "supported") flag(list.opt(name))?.let { add(name, it) }
                    }
                }
            }
        }

        private fun add(raw: String, supported: Boolean, alias: String? = null) {
            val token = raw.trim()
            val id = (alias?.trim() ?: token).lowercase().removePrefix("level:")
            if (!ReasoningSettings.isValidId(id)) return
            if (!supported) {
                denied += id
                denied += token.lowercase().removePrefix("level:")
                return
            }
            if (values.size >= 32 || !ReasoningSettings.isValidId(token)) return
            values[id] = when {
                gemini && !token.startsWith("level:", true) && !token.startsWith("budget:", true) -> "level:$token"
                else -> token
            }
        }
    }

    private fun flag(value: Any?): Boolean? = when (value) {
        is Boolean -> value
        is JSONObject -> value.opt("supported") as? Boolean
        else -> null
    }

    private fun boolean(obj: JSONObject, keys: List<String>): Boolean? =
        keys.mapNotNull { flag(obj.opt(it)) }.knownBoolean()

    private fun List<Boolean>.knownBoolean(): Boolean? = when {
        isEmpty() -> null
        any { !it } -> false
        else -> true
    }

    private fun supportLabel(supported: Boolean?) = when (supported) { true -> "上游声明支持"; false -> "上游声明不支持"; null -> "上游未声明" }
    private const val MAX_METADATA_CHARS = 65_536
}
