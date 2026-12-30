package cn.pocket.assistant.extensions.mcp

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

/** This adapter intentionally implements the session-based 2025 MCP protocol family. */
object McpLimits {
    val versions = listOf("2025-11-25", "2025-06-18", "2025-03-26")
    const val MAX_SERVERS = 12
    const val MAX_TOOLS = 128
    const val MAX_WIRE_BYTES = 1024 * 1024
    const val MAX_SCHEMA_BYTES = 24 * 1024
    const val MAX_ARGUMENT_BYTES = 64 * 1024
    const val MAX_STORE_BYTES = 8 * 1024 * 1024
}

class McpException(val code: String, message: String, val outcomeUnknown: Boolean = false) : Exception(message)

internal fun mcpCheck(condition: Boolean, code: String, message: String) {
    if (!condition) throw McpException(code, message)
}

internal fun mcpHash(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

internal fun canonicalJson(value: Any?, depth: Int = 0): String {
    require(depth <= 40) { "JSON 结构过深。" }
    return when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") {
            JSONObject.quote(it) + ":" + canonicalJson(value.get(it), depth + 1)
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonicalJson(value.get(it), depth + 1) }
        is String -> JSONObject.quote(value)
        is Boolean, is Number -> value.toString()
        else -> error("不支持的 JSON 值。")
    }
}

internal object McpEndpointPolicy {
    fun validate(raw: String, allowLocalHttp: Boolean): HttpUrl {
        val url = raw.trim().toHttpUrlOrNull() ?: throw McpException("invalid_url", "请输入完整 MCP HTTP 端点。")
        mcpCheck(url.username.isEmpty() && url.password.isEmpty() && url.fragment == null && url.query == null,
            "invalid_url", "端点不能包含账号、密码、查询参数或片段；凭据请填写在令牌栏。")
        val local = url.host == "localhost" || url.host == "::1" || privateIpv4(url.host)
        mcpCheck(url.isHttps || (url.scheme == "http" && allowLocalHttp && local), "insecure_url",
            "默认只允许 HTTPS；开发 HTTP 仅允许 localhost、回环或私有 IPv4 地址，并须手动开启。")
        return url
    }

    private fun privateIpv4(host: String): Boolean {
        val parts = host.split('.').map { it.toIntOrNull() ?: return false }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return false
        return parts[0] == 127 || parts[0] == 10 || (parts[0] == 172 && parts[1] in 16..31) ||
            (parts[0] == 192 && parts[1] == 168)
    }
}

data class McpToolInfo(
    val name: String,
    val description: String,
    val inputSchema: String,
    val fingerprint: String,
    val serverClaimsReadOnly: Boolean,
    val unsupportedReason: String? = null
) {
    internal fun json() = JSONObject().put("name", name).put("description", description)
        .put("schema", inputSchema).put("fingerprint", fingerprint).put("read_only_hint", serverClaimsReadOnly)
        .put("unsupported", unsupportedReason ?: JSONObject.NULL)

    companion object {
        internal fun fromRemote(value: JSONObject): McpToolInfo {
            val name = value.getString("name")
            mcpCheck(name.matches(Regex("[A-Za-z0-9_.-]{1,128}")), "invalid_tool", "服务返回了不受支持的工具名。")
            val schema = value.getJSONObject("inputSchema")
            mcpCheck(!schema.has("type") || schema.optString("type") == "object", "invalid_schema", "工具输入必须是 JSON 对象。")
            val normalized = canonicalJson(schema)
            mcpCheck(normalized.toByteArray().size <= McpLimits.MAX_SCHEMA_BYTES, "schema_too_large", "工具参数结构过大。")
            val description = value.optString("description", "").take(2000)
            val relevant = JSONObject().put("name", name).put("description", value.optString("description", ""))
                .put("inputSchema", schema).put("outputSchema", value.opt("outputSchema") ?: JSONObject.NULL)
                .put("annotations", value.optJSONObject("annotations") ?: JSONObject())
                .put("execution", value.optJSONObject("execution") ?: JSONObject())
            return McpToolInfo(name, description, normalized, mcpHash(canonicalJson(relevant)),
                value.optJSONObject("annotations")?.optBoolean("readOnlyHint", false) == true,
                if (value.optJSONObject("execution")?.optString("taskSupport") == "required") "此工具要求尚未支持的 MCP 异步任务协议。" else null)
        }

        internal fun fromStored(value: JSONObject): McpToolInfo {
            val result = McpToolInfo(value.getString("name"), value.getString("description"), value.getString("schema"),
                value.getString("fingerprint"), value.getBoolean("read_only_hint"), value.optString("unsupported").takeUnless { it.isBlank() || it == "null" })
            require(result.name.matches(Regex("[A-Za-z0-9_.-]{1,128}")) && result.fingerprint.matches(Regex("[a-f0-9]{64}")))
            require(result.inputSchema.toByteArray().size <= McpLimits.MAX_SCHEMA_BYTES)
            JSONObject(result.inputSchema)
            return result
        }
    }
}

internal data class McpServer(
    val id: String = UUID.randomUUID().toString(), val name: String, val url: String, val token: String = "",
    val allowLocalHttp: Boolean = false, val enabled: Boolean = false, val verifiedFingerprint: String? = null,
    val checkedAt: Long = 0, val protocolVersion: String? = null, val tools: List<McpToolInfo> = emptyList(),
    val grants: Map<String, String> = emptyMap(), val error: String? = null
) {
    fun fingerprint() = mcpHash("$url\u0000$token\u0000$allowLocalHttp")
    fun verified() = checkedAt > 0 && verifiedFingerprint == fingerprint()
    fun toolName(remoteName: String) = "mcp_${id.replace("-", "")}_${mcpHash(remoteName).take(24)}"
    fun validate(): McpServer {
        require(UUID.fromString(id).toString() == id)
        require(name.isNotBlank() && name.length <= 80 && name.none(Char::isISOControl))
        require(token.length <= 8192 && token.all { it.code in 0x21..0x7e })
        McpEndpointPolicy.validate(url, allowLocalHttp)
        require(tools.size <= McpLimits.MAX_TOOLS && tools.map { it.name }.distinct().size == tools.size)
        require(grants.all { (name, hash) -> tools.any { it.name == name && it.fingerprint == hash && it.unsupportedReason == null } })
        require(!enabled || verified())
        return this
    }
}

data class McpServerSummary(
    val id: String, val name: String, val url: String, val hasToken: Boolean, val allowLocalHttp: Boolean,
    val enabled: Boolean, val verified: Boolean, val checkedAt: Long, val protocolVersion: String?,
    val tools: List<McpToolInfo>, val enabledTools: Set<String>, val error: String?, val unresolvedCalls: Int
)
data class McpCatalogue(val loaded: Boolean = false, val servers: List<McpServerSummary> = emptyList(), val error: String? = null)

internal data class McpInvocation(val id: String, val taskId: String, val serverId: String, val tool: String,
    val contentHash: String, val state: String, val createdAt: Long)
internal data class McpStored(val servers: List<McpServer> = emptyList(), val calls: List<McpInvocation> = emptyList())

internal object McpStoreCodec {
    fun encode(value: McpStored): String {
        require(value.servers.size <= McpLimits.MAX_SERVERS && value.servers.map { it.id }.distinct().size == value.servers.size)
        require(value.calls.size <= 400)
        val servers = value.servers.map { s -> s.validate(); JSONObject().put("id", s.id).put("name", s.name).put("url", s.url)
            .put("token", s.token).put("local_http", s.allowLocalHttp).put("enabled", s.enabled)
            .put("verified", s.verifiedFingerprint ?: JSONObject.NULL).put("checked_at", s.checkedAt)
            .put("protocol", s.protocolVersion ?: JSONObject.NULL).put("tools", JSONArray(s.tools.map { it.json() }))
            .put("grants", JSONObject(s.grants)).put("error", s.error ?: JSONObject.NULL) }
        val calls = value.calls.map { c -> JSONObject().put("id", c.id).put("task", c.taskId).put("server", c.serverId)
            .put("tool", c.tool).put("hash", c.contentHash).put("state", c.state).put("at", c.createdAt) }
        return JSONObject().put("version", 1).put("servers", JSONArray(servers)).put("calls", JSONArray(calls)).toString()
            .also { require(it.toByteArray().size <= McpLimits.MAX_STORE_BYTES - 64) }
    }
    fun decode(text: String): McpStored {
        require(text.toByteArray().size <= McpLimits.MAX_STORE_BYTES)
        val root = JSONObject(text); require(root.getInt("version") == 1)
        val serverArray = root.getJSONArray("servers"); val callArray = root.getJSONArray("calls")
        require(serverArray.length() <= McpLimits.MAX_SERVERS && callArray.length() <= 400)
        fun JSONObject.optional(key: String) = optString(key).takeUnless { it.isBlank() || it == "null" }
        val result = McpStored((0 until serverArray.length()).map { i -> val s = serverArray.getJSONObject(i)
            val ts = s.getJSONArray("tools"); require(ts.length() <= McpLimits.MAX_TOOLS)
            val grants = s.getJSONObject("grants")
            McpServer(s.getString("id"), s.getString("name"), s.getString("url"), s.getString("token"), s.getBoolean("local_http"),
                s.getBoolean("enabled"), s.optional("verified"), s.getLong("checked_at"), s.optional("protocol"),
                (0 until ts.length()).map { McpToolInfo.fromStored(ts.getJSONObject(it)) },
                grants.keys().asSequence().associateWith { grants.getString(it) }, s.optional("error")).validate()
        }, (0 until callArray.length()).map { i -> val c = callArray.getJSONObject(i)
            McpInvocation(c.getString("id"), c.getString("task"), c.getString("server"), c.getString("tool"), c.getString("hash"), c.getString("state"), c.getLong("at"))
                .also { require(it.state in setOf("PENDING", "UNKNOWN", "COMPLETE", "NOT_SENT", "CHECKED")) }
        })
        require(result.servers.map { it.id }.distinct().size == result.servers.size && result.calls.map { it.id }.distinct().size == result.calls.size)
        return result
    }
}
