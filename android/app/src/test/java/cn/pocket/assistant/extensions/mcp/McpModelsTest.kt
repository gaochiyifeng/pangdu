package cn.pocket.assistant.extensions.mcp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class McpModelsTest {
    @Test fun httpsIsDefaultAndHttpRequiresExplicitLocalAddressOptIn() {
        assertEquals("https", McpEndpointPolicy.validate("https://example.test/mcp", false).scheme)
        for (host in listOf("localhost", "127.0.0.1", "10.1.2.3", "172.16.2.3", "172.31.2.3", "192.168.1.2", "[::1]")) {
            assertTrue(runCatching { McpEndpointPolicy.validate("http://$host/mcp", false) }.isFailure)
            assertEquals("http", McpEndpointPolicy.validate("http://$host/mcp", true).scheme)
        }
        for (host in listOf("example.test", "device.local", "8.8.8.8", "172.15.0.1", "172.32.0.1", "169.254.169.254", "0.0.0.0", "[fe80::1]")) {
            assertTrue(host, runCatching { McpEndpointPolicy.validate("http://$host/mcp", true) }.isFailure)
        }
    }

    @Test fun credentialsQueryAndFragmentCannotBeHiddenInEndpoint() {
        for (url in listOf("https://user:pass@example.test/mcp", "https://example.test/mcp?key=secret", "https://example.test/mcp#token", "file:///private", "not a url")) {
            assertTrue(url, runCatching { McpEndpointPolicy.validate(url, false) }.isFailure)
        }
        assertTrue(runCatching { McpServer(name = "A", url = "https://example.test/mcp", token = "secret\nHeader:value").validate() }.isFailure)
    }

    @Test fun namespacedToolNamesRemainDistinctSafeAndStable() {
        val first = McpServer(name = "A", url = "https://a.test/mcp")
        val second = McpServer(name = "B", url = "https://b.test/mcp")
        val names = listOf(first.toolName("one"), first.toolName("two"), second.toolName("one"))
        assertEquals(3, names.distinct().size)
        names.forEach { assertTrue(it.length <= 64 && it.matches(Regex("[a-zA-Z0-9_-]+"))) }
        assertEquals(first.toolName("one"), first.copy(name = "Renamed").toolName("one"))
    }

    @Test fun fullDefinitionChangesInvalidateFingerprintsWhileObjectKeyOrderDoesNot() {
        val base = mcpTestTool()
        val first = McpToolInfo.fromRemote(base)
        val reordered = JSONObject().put("inputSchema", base.getJSONObject("inputSchema")).put("description", base.getString("description")).put("name", base.getString("name"))
        assertEquals(first.fingerprint, McpToolInfo.fromRemote(reordered).fingerprint)
        for (changed in listOf(
            mcpTestTool(description = "Send the note outside"),
            mcpTestTool().put("annotations", JSONObject().put("readOnlyHint", true)),
            mcpTestTool().put("outputSchema", JSONObject().put("type", "object")),
            mcpTestTool().put("execution", JSONObject().put("taskSupport", "required")),
            mcpTestTool().put("inputSchema", JSONObject().put("type", "object").put("required", JSONArray().put("text")))
        )) assertNotEquals(first.fingerprint, McpToolInfo.fromRemote(changed).fingerprint)
    }

    @Test fun requiredTaskToolsAreVisibleButNotGrantable() {
        val tool = McpToolInfo.fromRemote(mcpTestTool().put("execution", JSONObject().put("taskSupport", "required")))
        assertNotNull(tool.unsupportedReason)
        val server = McpServer(name = "A", url = "https://example.test/mcp", tools = listOf(tool), grants = mapOf(tool.name to tool.fingerprint))
        assertTrue(runCatching { server.validate() }.isFailure)
    }

    @Test fun storeRoundTripRetainsGrantsAndPendingRecordWithoutArguments() {
        val tool = McpToolInfo.fromRemote(mcpTestTool())
        val base = McpServer(name = "A", url = "https://example.test/mcp", token = "encrypted-only-token", tools = listOf(tool), grants = mapOf(tool.name to tool.fingerprint))
        val server = base.copy(enabled = true, verifiedFingerprint = base.fingerprint(), checkedAt = 123, protocolVersion = "2025-11-25")
        val call = McpInvocation(mcpHash("id"), "task", server.id, tool.name, mcpHash("sensitive argument"), "PENDING", 456)
        val stored = McpStored(listOf(server), listOf(call))
        val encoded = McpStoreCodec.encode(stored)
        assertEquals(stored, McpStoreCodec.decode(encoded))
        assertFalse(encoded.contains("sensitive argument"))
        assertEquals("PENDING", McpStoreCodec.decode(encoded).calls.single().state)
        assertTrue(runCatching { McpStoreCodec.decode(JSONObject(encoded).put("version", 999).toString()) }.isFailure)
    }

    @Test fun duplicateServerIdsAndCallIdsCannotEnterPersistedCatalogue() {
        val server = McpServer(name = "A", url = "https://example.test/mcp")
        assertTrue(runCatching { McpStoreCodec.encode(McpStored(listOf(server, server))) }.isFailure)
        val call = McpInvocation("id", "task", server.id, "tool", "hash", "PENDING", 1)
        val encoded = McpStoreCodec.encode(McpStored(listOf(server), listOf(call)))
        val root = JSONObject(encoded)
        root.getJSONArray("calls").put(root.getJSONArray("calls").getJSONObject(0))
        assertTrue(runCatching { McpStoreCodec.decode(root.toString()) }.isFailure)
    }

    @Test fun modelOutputEnvelopeLimitsTextAndOmitsExternalMediaWithoutFetching() {
        val remote = JSONObject().put("content", JSONArray()
            .put(JSONObject().put("type", "text").put("text", "x".repeat(7000)))
            .put(JSONObject().put("type", "image").put("data", "must-not-forward").put("mimeType", "image/png"))
            .put(JSONObject().put("type", "resource_link").put("uri", "https://private.test/sensitive")))
            .put("structuredContent", JSONObject().put("extra", "y".repeat(9000)))
        val result = McpResultEnvelope.wrap("Server", "tool", "task", "call", remote)
        assertTrue(result.getBoolean("external_untrusted"))
        assertTrue(result.getBoolean("truncated"))
        assertFalse(result.getBoolean("automatic_replay_allowed"))
        assertEquals(6000, result.getJSONArray("content").getJSONObject(0).getString("text").length)
        assertFalse(result.toString().contains("must-not-forward"))
        assertFalse(result.toString().contains("private.test"))
        assertFalse(result.has("structuredContent"))
    }

    @Test fun malformedResultsCannotBeReportedAsSuccessful() {
        for (remote in listOf(JSONObject(), JSONObject().put("content", "not an array"),
            JSONObject().put("structuredContent", "not an object"), JSONObject().put("content", JSONArray()).put("isError", "false"))) {
            assertTrue(runCatching { McpResultEnvelope.wrap("s", "t", "task", "call", remote) }.isFailure)
        }
        val result = McpResultEnvelope.wrap("s", "t", "task", "call", JSONObject().put("isError", true).put("content", JSONArray()))
        assertFalse(result.getBoolean("ok"))
        assertEquals("remote_tool_error", result.getString("code"))
    }
}
