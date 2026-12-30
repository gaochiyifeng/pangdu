package cn.pocket.assistant.core

/**
 * Exact model IDs checked against https://developers.openai.com/api/docs/models/ on 2026-11-06.
 * Each entry is documented at /<model-id>; dated snapshots appear on the alias's page.
 * A relay's explicit capability declaration replaces these fallbacks. Never guess from a prefix.
 */
internal object ReasoningProfiles {
    private val minimalToHigh = listOf("minimal", "low", "medium", "high")
    private val noneToHigh = listOf("none", "low", "medium", "high")
    private val noneToXHigh = noneToHigh + "xhigh"
    private val lowToXHigh = listOf("low", "medium", "high", "xhigh")
    private val noneToMax = noneToXHigh + "max"
    private val lowToMax = lowToXHigh + "max"

    private val openAi = buildMap {
        listOf("gpt-5", "gpt-5-2025-08-07").forEach { put(it, minimalToHigh) }
        listOf("gpt-5.1", "gpt-5.1-2025-11-13").forEach { put(it, noneToHigh) }
        listOf(
            "gpt-5.2", "gpt-5.2-2025-12-11", "gpt-5.4", "gpt-5.4-2026-03-05",
            "gpt-5.4-mini", "gpt-5.4-mini-2026-03-17", "gpt-5.4-nano", "gpt-5.4-nano-2026-03-17",
            "gpt-5.5", "gpt-5.5-2026-04-23"
        ).forEach { put(it, noneToXHigh) }
        put("gpt-5.3-codex", lowToXHigh)
        listOf("gpt-5.6", "gpt-5.6-sol", "gpt-5.6-terra", "gpt-5.6-luna", "gpt-6-sol", "gpt-6-luna", "gpt-6.1-terra")
            .forEach { put(it, noneToMax) }
        listOf("gpt-6-astra", "gpt-6.1-sol").forEach { put(it, lowToMax) }
    }

    // Exact IDs from Claude's effort/thinking tables, checked 2026-11-07. Unknown aliases never inherit.
    private val claudeEfforts = buildMap {
        listOf("claude-opus-5-5", "claude-opus-5", "claude-opus-4-8", "claude-opus-4-7",
            "claude-sonnet-5-5", "claude-sonnet-5", "claude-haiku-5-5", "claude-fable-5-1",
            "claude-fable-5", "claude-mythos-5-1", "claude-mythos-5").forEach { put(it, lowToMax) }
        listOf("claude-opus-4-6", "claude-sonnet-4-6", "claude-mythos-preview").forEach {
            put(it, listOf("low", "medium", "high", "max"))
        }
        listOf("claude-opus-4-5", "claude-opus-4-5-20251101").forEach { put(it, listOf("low", "medium", "high")) }
    }
    private val claudeThinking = buildMap {
        listOf("claude-opus-5-5", "claude-fable-5-1", "claude-fable-5", "claude-mythos-5-1", "claude-mythos-5")
            .forEach { put(it, listOf("adaptive")) }
        put("claude-sonnet-5-5", listOf("adaptive", "between_tools"))
        listOf("claude-opus-5", "claude-sonnet-5", "claude-haiku-5-5", "claude-opus-4-8", "claude-opus-4-7")
            .forEach { put(it, listOf("adaptive", "disabled")) }
        listOf("claude-opus-4-6", "claude-sonnet-4-6").forEach { put(it, listOf("adaptive", "enabled", "disabled")) }
        put("claude-mythos-preview", listOf("adaptive", "enabled"))
        listOf("claude-opus-4-5", "claude-opus-4-5-20251101", "claude-sonnet-4-5", "claude-sonnet-4-5-20250929",
            "claude-haiku-4-5", "claude-haiku-4-5-20251001").forEach { put(it, listOf("enabled", "disabled")) }
    }

    fun efforts(protocol: Protocol, modelId: String?): List<String> = when (protocol) {
        Protocol.RESPONSES, Protocol.CHAT_COMPLETIONS -> openAi[modelId].orEmpty()
        Protocol.ANTHROPIC -> claudeEfforts[modelId].orEmpty()
        else -> emptyList()
    }

    fun thinkingModes(modelId: String?): List<String> = claudeThinking[modelId].orEmpty()
    fun restrictedThinkingEffort(modelId: String, mode: String?, effort: String?): Boolean =
        effort in setOf("xhigh", "max") && ((modelId in setOf("claude-opus-5", "claude-haiku-5-5") && mode == "disabled") ||
            (modelId == "claude-sonnet-5-5" && mode == "between_tools"))
}
