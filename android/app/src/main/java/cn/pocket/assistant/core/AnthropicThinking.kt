package cn.pocket.assistant.core

/** Thinking mode is separate from effort. Null/auto preserves the model's actual default. */
object AnthropicThinking {
    fun label(mode: String?): String = when (mode) {
        null, "auto" -> "自动"
        "adaptive" -> "自适应"
        "enabled" -> "预算思考"
        "disabled" -> "关闭思考"
        "between_tools" -> "仅工具间思考"
        else -> mode
    }

    internal data class Request(val mode: String?, val budget: Int?, val effort: String?)

    /** A legacy budget mapping is a thinking setting, never an output_config.effort. */
    internal fun request(connection: Connection, modelId: String, wire: String?): Request {
        val legacy = wire?.takeIf { it.startsWith("budget:") }?.substringAfter(':')?.toIntOrNull()
        val selected = connection.anthropicThinking?.takeUnless { it == "auto" }
        val mode = selected ?: if (legacy != null) "enabled" else null
        if (mode != null && mode !in modes) throw RelayException("Anthropic 思考模式无效")
        if (legacy != null && mode != "enabled") {
            throw RelayException("预算档位与当前思考模式冲突，请改用预算思考或将推理强度设为自动。")
        }
        val explicitBudget = connection.anthropicThinkingBudget.takeIf { selected == "enabled" }
        if (legacy != null && explicitBudget != null && legacy != explicitBudget) {
            throw RelayException("档位预算和思考预算不一致，请保留一项或设为相同的数值。")
        }
        val budget = if (mode == "enabled") {
            val tokens = legacy ?: explicitBudget ?: throw RelayException("请填写思考预算。")
            if (tokens < 1024 || tokens >= connection.maxOutputTokens) {
                throw RelayException("思考预算需至少 1024，且小于输出 Token 上限。")
            }
            tokens
        } else null
        val effort = wire.takeIf { legacy == null }
        if (ReasoningProfiles.restrictedThinkingEffort(modelId, mode, effort?.lowercase())) {
            throw RelayException("当前思考模式仅支持 high 及以下强度，请切换为自适应或降低强度。")
        }
        return Request(mode, budget, effort)
    }

    internal val modes = listOf("adaptive", "enabled", "disabled", "between_tools")

    fun validate(connection: Connection, model: ModelInfo?, effort: String): String? {
        if (connection.protocol != Protocol.ANTHROPIC) return null
        val capabilities = ModelCapabilitiesResolver.resolve(connection, model)
        val wire = if (effort == "auto") null else capabilities.effortMapping[effort]
            ?: return "当前型号不支持所选推理档位，请重新选择。"
        val maxTokens = minOf(connection.maxOutputTokens, model?.let { ModelContextLimits.stored(it).output } ?: Int.MAX_VALUE)
        val config = try {
            request(connection.copy(maxOutputTokens = maxTokens), model?.id.orEmpty(), wire)
        } catch (e: RelayException) {
            return e.message
        }
        // Explicit merchant budgets remain usable on an alias with no mode declaration.
        val manualBudget = wire?.startsWith("budget:") == true && capabilities.thinkingModes.isEmpty()
        if (config.mode != null && config.mode !in capabilities.thinkingModes && !manualBudget) {
            return "当前型号没有声明支持 ${label(config.mode)}，请重新选择思考模式。"
        }
        return null
    }
}
