package cn.pocket.assistant

import cn.pocket.assistant.core.*
import cn.pocket.assistant.attachments.AttachmentKind
import cn.pocket.assistant.attachments.AttachmentLimits
import cn.pocket.assistant.attachments.AttachmentRef
import org.json.JSONArray
import org.json.JSONObject
import cn.pocket.assistant.context.ConversationModelOptions
import cn.pocket.assistant.context.ContextSummarySnapshot

data class Manufacturer(val id: String, val name: String, val description: String, val protocol: Protocol = Protocol.CHAT_COMPLETIONS, val defaultBaseUrl: String = "")
val manufacturers = listOf(
    Manufacturer("anthropic", "Claude", "Anthropic (只支持官方或中转 API Key)", Protocol.ANTHROPIC, "https://api.anthropic.com/v1"),
    Manufacturer("openai", "OpenAI", "GPT / o3 / Codex", Protocol.RESPONSES, "https://api.openai.com/v1"),
    Manufacturer("gemini", "Gemini", "Google (只支持官方或中转 API Key)", Protocol.GEMINI, "https://generativelanguage.googleapis.com/v1beta"),
    Manufacturer("openrouter", "OpenRouter", "使用 API Key 连接，测试通过后可选择模型", Protocol.CHAT_COMPLETIONS, "https://openrouter.ai/api/v1"),
    Manufacturer("deepseek", "DeepSeek", "深度求索 DeepSeek-V3 / R1", Protocol.CHAT_COMPLETIONS, "https://api.deepseek.com/v1"),
    Manufacturer("siliconflow", "硅基流动 SiliconFlow", "国内高速开源模型聚合", Protocol.CHAT_COMPLETIONS, "https://api.siliconflow.cn/v1"),
    Manufacturer("qwen", "通义千问 Qwen", "阿里云百炼 / DashScope", Protocol.CHAT_COMPLETIONS, "https://dashscope.aliyuncs.com/compatible-mode/v1"),
    Manufacturer("doubao", "豆包 Doubao", "字节跳动火山方舟", Protocol.CHAT_COMPLETIONS, "https://ark.cn-beijing.volces.com/api/v3"),
    Manufacturer("kimi", "Kimi (月之暗面)", "Moonshot AI", Protocol.CHAT_COMPLETIONS, "https://api.moonshot.cn/v1"),
    Manufacturer("zhipu", "智谱 GLM", "智谱清言 BigModel", Protocol.CHAT_COMPLETIONS, "https://open.bigmodel.cn/api/paas/v4"),
    Manufacturer("minimax", "MiniMax", "海螺 AI MiniMax", Protocol.CHAT_COMPLETIONS, "https://api.minimax.chat/v1"),
    Manufacturer("grok", "Grok (xAI)", "xAI 官方接口", Protocol.CHAT_COMPLETIONS, "https://api.x.ai/v1"),
    Manufacturer("stepfun", "阶跃星辰 StepFun", "Step-1 / Step-2 多模态模型", Protocol.CHAT_COMPLETIONS, "https://api.stepfun.com/v1"),
    Manufacturer("yi", "零一万物 Yi", "Yi-Lightning / Yi-Large", Protocol.CHAT_COMPLETIONS, "https://api.lingyiwanwu.com/v1"),
    Manufacturer("baichuan", "百川智能 Baichuan", "Baichuan4 系列", Protocol.CHAT_COMPLETIONS, "https://api.baichuan-ai.com/v1"),
    Manufacturer("hunyuan", "腾讯混元", "混元 OpenAI 兼容接口", Protocol.CHAT_COMPLETIONS, "https://api.hunyuan.cloud.tencent.com/v1"),
    Manufacturer("spark", "讯飞星火", "星火大模型 API", Protocol.CHAT_COMPLETIONS, "https://spark-api-open.xf-yun.com/v1"),
    Manufacturer("groq", "Groq", "LPU 超高速推理云", Protocol.CHAT_COMPLETIONS, "https://api.groq.com/openai/v1"),
    Manufacturer("together", "Together AI", "开源模型云平台", Protocol.CHAT_COMPLETIONS, "https://api.together.xyz/v1"),
    Manufacturer("fireworks", "Fireworks AI", "高速生成式 AI 接口", Protocol.CHAT_COMPLETIONS, "https://api.fireworks.ai/inference/v1"),
    Manufacturer("mistral", "Mistral AI", "Mistral Large / Codestral", Protocol.CHAT_COMPLETIONS, "https://api.mistral.ai/v1"),
    Manufacturer("perplexity", "Perplexity", "Sonar 联网推理模型", Protocol.CHAT_COMPLETIONS, "https://api.perplexity.ai"),
    Manufacturer("antigravity", "Antigravity", "按中转站提供的协议配置"),
    Manufacturer("typesafe", "TypeSafe / Jev", "按中转站提供的协议配置"),
    Manufacturer("opencode", "OpenCode", "按中转站提供的协议配置"),
    Manufacturer("commandcode", "Command Code", "按中转站提供的协议配置"),
    Manufacturer("cline", "Cline", "按中转站提供的协议配置"),
    Manufacturer("custom", "其他兼容平台", "自定义中转站与请求协议")
)
data class SavedConnection(val connection: Connection, val models: List<ModelInfo> = emptyList(), val verifiedModel: String? = null, val error: String? = null) {
    val ready get() = verifiedModel != null && models.any { it.id == verifiedModel }
}
data class LocalProject(val id: String, val name: String)
data class StoredState(
    val connections: List<SavedConnection> = emptyList(),
    val selectedConnection: String? = null,
    val selectedModel: String? = null,
    val sessions: Map<String, List<Turn>> = emptyMap(),
    val memories: List<String> = emptyList(),
    val assistantStyle: String = "温柔、简洁、准确；把任务完成情况说清楚",
    val activeConversationKey: String? = null,
    val archivedConversationKeys: Set<String> = emptySet(),
    val readOnlyConversationKeys: Set<String> = emptySet(),
    val conversationUpdatedAt: Map<String, Long> = emptyMap(),
    val projects: List<LocalProject> = emptyList(),
    val conversationProjects: Map<String, String> = emptyMap(),
    val selectedProjectFilter: String = "all",
    val conversationRoutes: Map<String, ConversationRoute> = emptyMap(),
    val conversationContextStarts: Map<String, Int> = emptyMap(),
    val taskRuns: Map<String, List<cn.pocket.assistant.tasks.TaskTrace>> = emptyMap(),
    val conversationModelOptions: Map<String, Map<String, ConversationModelOptions>> = emptyMap(),
    val conversationSummaries: Map<String, ContextSummarySnapshot> = emptyMap(),
    val restoredDrafts: Map<String, String> = emptyMap()
)

/** All persistence, including keys and protocol continuation blocks, is encrypted by SecureStore. */
object StateJson {
    fun encode(state: StoredState): String = JSONObject().apply {
        put("version", 7)
        put("selectedConnection", state.selectedConnection)
        put("selectedModel", state.selectedModel)
        put("memories", JSONArray(state.memories))
        put("assistantStyle", state.assistantStyle)
        put("activeConversationKey", state.activeConversationKey)
        put("archivedConversationKeys", JSONArray(state.archivedConversationKeys.toList()))
        put("readOnlyConversationKeys", JSONArray(state.readOnlyConversationKeys.toList()))
        if (state.restoredDrafts.isNotEmpty()) put("restoredDrafts", JSONObject(state.restoredDrafts.filterKeys { it in state.sessions }))
        put("conversationUpdatedAt", JSONObject(state.conversationUpdatedAt))
        put("projects", JSONArray(state.projects.map { JSONObject().put("id", it.id).put("name", it.name) }))
        put("conversationProjects", JSONObject(state.conversationProjects))
        put("selectedProjectFilter", state.selectedProjectFilter)
        put("conversationRoutes", JSONObject().apply { state.conversationRoutes.forEach { (key, route) ->
            require(route.connectionId.isNotBlank() && route.modelId.isNotBlank()) { "对话模型路由无效。" }
            put(key, JSONObject().put("connectionId", route.connectionId).put("modelId", route.modelId).put("control", route.control))
        } })
        put("conversationContextStarts", JSONObject(state.conversationContextStarts))
        put("conversationModelOptions", JSONObject().apply { state.conversationModelOptions.forEach { (key, settings) ->
            put(key, JSONObject().apply { settings.forEach { (model, options) -> put(model, options.toJson()) } })
        } })
        put("conversationSummaries", JSONObject().apply { state.conversationSummaries.forEach { (key, summary) -> put(key, summary.toJson()) } })
        put("taskRuns", JSONObject().apply { state.taskRuns.forEach { (key, runs) -> put(key, JSONArray(runs.map { it.toJson() })) } })
        put("connections", JSONArray().apply { state.connections.forEach { saved ->
            val c = saved.connection
            put(JSONObject().apply {
                put("id", c.id); put("platform", c.platformId); put("name", c.name)
                put("url", c.baseUrl); put("key", c.apiKey); put("protocol", c.protocol.name)
                put("modelsPath", c.modelsPath); put("mapping", JSONObject(c.effortMapping))
                put("maxOutputTokens", c.maxOutputTokens); put("anthropicVersion", c.anthropicVersion)
                put("chatTokenParameter", c.chatTokenParameter)
                put("anthropicThinking", c.anthropicThinking); put("anthropicThinkingBudget", c.anthropicThinkingBudget)
                put("streaming", c.streaming)
                put("verifiedModel", saved.verifiedModel); put("error", saved.error)
                put("models", JSONArray().apply { saved.models.forEach { m -> put(JSONObject().apply {
                    put("id", m.id); put("name", m.name); put("context", m.contextWindow); put("metadata", m.metadata)
                    put("inputLimit", m.inputTokenLimit); put("outputLimit", m.outputTokenLimit); put("capabilitiesFetchedAt", m.capabilitiesFetchedAtMillis)
                }) } })
            })
        } })
        put("sessions", JSONObject().apply { state.sessions.forEach { (key, turns) -> put(key, JSONArray().apply {
            turns.forEach { turn -> put(JSONObject().apply {
                put("role", turn.role); put("text", ConversationReplay.forHistoryBoundary(turn).text); put("toolCallId", turn.toolCallId)
                // Provider continuation data may duplicate the transient PC proposal's directory and prompt.
                if (turn.toolCalls.none { it.name == "pc_run_agent" }) put("native", turn.native)
                if (turn.internalNote) put("internalNote", true)
                storedChatCard(turn.card)?.let { put("card", it) }
                turn.replyModel?.let { model ->
                    put("replyModel", JSONObject().put("vendor", model.vendor).put("id", model.id)
                        .put("name", model.name).put("effort", model.effort))
                }
                put("attachments", JSONArray().apply { turn.attachments.forEach { ref ->
                    ref.requireValid()
                    put(JSONObject().put("id", ref.id).put("name", ref.name).put("mimeType", ref.mimeType)
                        .put("kind", ref.kind.name).put("sizeBytes", ref.sizeBytes).put("sha256", ref.sha256)
                        .put("width", ref.width).put("height", ref.height))
                } })
                put("calls", JSONArray().apply { turn.toolCalls.forEach { call -> put(JSONObject().apply {
                    put("id", call.id); put("name", call.name)
                    put("arguments", if (call.name == "pc_run_agent") "{}" else call.arguments)
                }) } })
            }) }
        }) } })
    }.toString()

    fun decode(text: String): StoredState {
        val root = JSONObject(text)
        require(root.getInt("version") in 1..7) { "本地数据版本不支持，请保留原文件并升级 App。" }
        val records = root.getJSONArray("connections")
        val connections = (0 until records.length()).map { i ->
            val o = records.getJSONObject(i)
            val mapping = o.optJSONObject("mapping") ?: JSONObject()
            val c = Connection(o.getString("id"), o.getString("platform"), o.getString("name"), o.getString("url"), o.getString("key"),
                Protocol.valueOf(o.getString("protocol")), o.optString("modelsPath", "models"),
                mapping.keys().asSequence().associateWith { mapping.getString(it) }, o.optInt("maxOutputTokens", 4096), o.optString("anthropicVersion", "2023-06-01"),
                o.optString("chatTokenParameter", "max_tokens"),
                anthropicThinking = o.nullable("anthropicThinking"),
                anthropicThinkingBudget = o.optInt("anthropicThinkingBudget", 0).takeIf { it > 0 },
                streaming = o.optBoolean("streaming", true))
            val models = o.getJSONArray("models")
            SavedConnection(c, (0 until models.length()).map { j -> models.getJSONObject(j).let { m ->
                ModelInfo(m.getString("id"), m.optString("name", m.getString("id")), if (m.has("context") && !m.isNull("context")) m.getInt("context") else null, m.optString("metadata", ""),
                    m.optInt("inputLimit", 0).takeIf { it > 0 }, m.optInt("outputLimit", 0).takeIf { it > 0 }, m.optLong("capabilitiesFetchedAt", 0))
            } }, o.nullable("verifiedModel"), o.nullable("error"))
        }
        val sessions = root.optJSONObject("sessions") ?: JSONObject()
        return StoredState(connections, root.nullable("selectedConnection"), root.nullable("selectedModel"), sessions.keys().asSequence().associateWith { key ->
            val items = sessions.getJSONArray(key)
            (0 until items.length()).map { i -> items.getJSONObject(i).let { o ->
                val calls = o.optJSONArray("calls") ?: JSONArray()
                val files = o.optJSONArray("attachments") ?: JSONArray()
                require(files.length() <= AttachmentLimits.MAX_FILES) { "本地消息附件数量无效。" }
                val attachments = (0 until files.length()).map { n -> files.getJSONObject(n).let { a ->
                    AttachmentRef(a.getString("id"), a.getString("name"), a.getString("mimeType"), AttachmentKind.valueOf(a.getString("kind")),
                        a.getInt("sizeBytes"), a.getString("sha256"), a.optInt("width"), a.optInt("height")).requireValid()
                } }
                require(attachments.isEmpty() || o.getString("role") == "user") { "本地附件所属消息角色无效。" }
                Turn(o.getString("role"), o.getString("text"), (0 until calls.length()).map { j -> calls.getJSONObject(j).let {
                    ToolCall(it.getString("id"), it.getString("name"), it.getString("arguments"))
                } }, o.nullable("toolCallId"), o.nullable("native"), attachments = attachments, internalNote = o.optBoolean("internalNote", false),
                    card = storedChatCard(o.nullable("card")), replyModel = o.optJSONObject("replyModel")?.let { model ->
                        ReplyModel(model.optString("vendor"), model.optString("id"), model.optString("name"), model.optString("effort"))
                    }).let(ConversationReplay::forHistoryBoundary)
            } }
        }, memories = root.optJSONArray("memories")?.let { array -> (0 until array.length()).map { array.getString(it) } }.orEmpty(),
            assistantStyle = root.optString("assistantStyle", "温柔、简洁、准确；把任务完成情况说清楚"),
            activeConversationKey = root.nullable("activeConversationKey"),
            archivedConversationKeys = root.stringSet("archivedConversationKeys"),
            readOnlyConversationKeys = root.stringSet("readOnlyConversationKeys"),
            restoredDrafts = root.optJSONObject("restoredDrafts")?.let { values ->
                values.keys().asSequence().filter { sessions.has(it) }.associateWith { values.getString(it) }
            }.orEmpty(),
            conversationUpdatedAt = root.optJSONObject("conversationUpdatedAt")?.let { values -> values.keys().asSequence().associateWith { values.getLong(it) } }.orEmpty(),
            projects = root.optJSONArray("projects")?.let { array -> (0 until array.length()).map { index -> array.getJSONObject(index).let { LocalProject(it.getString("id"), it.getString("name")) } } }.orEmpty(),
            conversationProjects = root.optJSONObject("conversationProjects")?.let { values -> values.keys().asSequence().associateWith { values.getString(it) } }.orEmpty(),
            selectedProjectFilter = root.optString("selectedProjectFilter", "all"),
            conversationRoutes = root.optJSONObject("conversationRoutes")?.let { values -> values.keys().asSequence().associateWith { key ->
                val value = values.getJSONObject(key)
                ConversationRoute(value.getString("connectionId"), value.getString("modelId"), value.getBoolean("control")).also {
                    require(it.connectionId.isNotBlank() && it.modelId.isNotBlank()) { "本地对话模型路由无效。" }
                }
            } }.orEmpty(),
            conversationContextStarts = root.optJSONObject("conversationContextStarts")?.let { values -> values.keys().asSequence().associateWith { values.getInt(it) } }.orEmpty(),
            conversationModelOptions = root.optJSONObject("conversationModelOptions")?.let { values -> values.keys().asSequence().associateWith { key ->
                val settings = values.getJSONObject(key)
                settings.keys().asSequence().associateWith { ConversationModelOptions.fromJson(settings.getJSONObject(it)) }
            } }.orEmpty(),
            conversationSummaries = root.optJSONObject("conversationSummaries")?.let { values -> values.keys().asSequence().mapNotNull { key ->
                ContextSummarySnapshot.fromJson(values.getJSONObject(key))?.takeIf { it.conversationId == key }?.let { key to it }
            }.toMap() }.orEmpty(),
            taskRuns = root.optJSONObject("taskRuns")?.let { values -> values.keys().asSequence().associateWith { key ->
                val array = values.getJSONArray(key)
                (0 until array.length()).map { cn.pocket.assistant.tasks.TaskTrace.fromJson(array.getJSONObject(it)) }
            } }.orEmpty())
    }
    private fun JSONObject.nullable(key: String): String? = if (has(key) && !isNull(key)) getString(key) else null
    private fun JSONObject.stringSet(key: String): Set<String> = optJSONArray(key)?.let { items -> (0 until items.length()).map { items.getString(it) }.toSet() }.orEmpty()
}
