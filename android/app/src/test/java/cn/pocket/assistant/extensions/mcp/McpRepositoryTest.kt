package cn.pocket.assistant.extensions.mcp

import cn.pocket.assistant.core.ToolCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class McpMemoryStore(initial: McpStored = McpStored()) : McpPersistence {
    @Volatile var value = initial
    @Volatile var failCompletedCommit = false
    override fun load(): McpStored = value
    override fun save(value: McpStored) {
        if (failCompletedCommit && value.calls.any { it.state == "COMPLETE" }) throw IOException("simulated disk full")
        this.value = McpStoreCodec.decode(McpStoreCodec.encode(value))
    }
}

class McpRepositoryTest {
    private suspend fun prepared(fixture: McpTestServer, memory: McpMemoryStore = McpMemoryStore()): Pair<McpRegistry, String> {
        val registry = McpRegistry(McpRepository(memory))
        val id = registry.saveServer(name = "Fixture", url = fixture.url, token = "separate-mcp-token", allowLocalHttp = true)
        registry.testConnection(id)
        registry.saveToolGrants(id, setOf("write_note"))
        registry.setEnabled(id, true)
        return registry to id
    }
    private fun call(registry: McpRegistry, id: String = "call-one", text: String = "hello") =
        ToolCall(id, registry.specs().single().name, JSONObject().put("text", text).toString())

    @Test fun defaultsAndDiscoveryNeverGrantExecutionImplicitly() = runBlocking {
        McpTestServer().use { fixture ->
            val registry = McpRegistry(McpRepository(McpMemoryStore()))
            val id = registry.saveServer(name = "Fixture", url = fixture.url, allowLocalHttp = true)
            assertFalse(registry.catalogue.value.servers.single().enabled)
            assertFalse(registry.catalogue.value.servers.single().verified)
            assertTrue(registry.specs().isEmpty())
            assertEquals("not_verified", (runCatching { registry.setEnabled(id, true) }.exceptionOrNull() as McpException).code)
            registry.testConnection(id)
            assertTrue(registry.catalogue.value.servers.single().verified)
            assertFalse(registry.catalogue.value.servers.single().enabled)
            assertTrue(registry.catalogue.value.servers.single().enabledTools.isEmpty())
            registry.setEnabled(id, true)
            assertTrue(registry.specs().isEmpty())
            registry.saveToolGrants(id, setOf("write_note"))
            assertEquals(1, registry.specs().size)
            assertEquals(0, fixture.count("tools/call"))
            registry.setEnabled(id, false)
        }
    }

    @Test fun missingParentTaskCapabilityFailsClosedEvenWhenServiceIsGranted() = runBlocking {
        McpTestServer().use { fixture ->
            val (registry, id) = prepared(fixture)
            val request = call(registry)
            assertEquals("task_tools_disabled", JSONObject(registry.execute(request, "task", false)).getString("code"))
            assertEquals("task_tools_disabled", JSONObject(registry.execute(request)).getString("code"))
            assertEquals("task_tools_disabled", JSONObject(registry.execute(request, "", true)).getString("code"))
            assertEquals(0, fixture.count("tools/call"))
            registry.setEnabled(id, false)
        }
    }

    @Test fun successfulResultIsTaggedAndSameInvocationNeverResends() = runBlocking {
        McpTestServer().use { fixture ->
            val memory = McpMemoryStore()
            val (registry, id) = prepared(fixture, memory)
            val request = call(registry)
            val result = JSONObject(registry.execute(request, "task", true))
            assertTrue(result.getBoolean("ok"))
            assertTrue(result.getBoolean("external_untrusted"))
            assertFalse(result.getBoolean("automatic_replay_allowed"))
            assertEquals("COMPLETE", memory.value.calls.single().state)
            val duplicate = JSONObject(registry.execute(request, "task", true))
            assertEquals("duplicate_invocation", duplicate.getString("code"))
            assertFalse(duplicate.getBoolean("outcome_unknown"))
            assertEquals(1, fixture.count("tools/call"))
            registry.setEnabled(id, false)
        }
    }

    @Test fun internalAndCustomRpcErrorsBlockMatchingActionUnderNewCallId() = runBlocking {
        for (code in listOf(-32603, -32050)) McpTestServer().use { fixture ->
            fixture.customize = { request -> if (request.optString("method") == "tools/call") {
                MockResponse().setHeader("Content-Type", "application/json").setBody(JSONObject().put("jsonrpc", "2.0")
                    .put("id", request.get("id")).put("error", JSONObject().put("code", code).put("message", "error after external action")).toString())
            } else null }
            val memory = McpMemoryStore()
            val (registry, id) = prepared(fixture, memory)
            val result = JSONObject(registry.execute(call(registry), "task", true))
            assertEquals("rpc_error", result.getString("code"))
            assertTrue(result.getBoolean("outcome_unknown"))
            assertEquals("UNKNOWN", memory.value.calls.single().state)
            val duplicate = JSONObject(registry.execute(call(registry, "new-call"), "task", true))
            assertEquals("unresolved_invocation", duplicate.getString("code"))
            assertTrue(duplicate.getBoolean("outcome_unknown"))
            assertEquals(1, fixture.count("tools/call"))
            registry.setEnabled(id, false)
        }
    }

    @Test fun explicitInvalidParametersAreKnownFailureAndNotReplayedAutomatically() = runBlocking {
        McpTestServer().use { fixture ->
            fixture.customize = { request -> if (request.optString("method") == "tools/call") {
                MockResponse().setHeader("Content-Type", "application/json").setBody(JSONObject().put("jsonrpc", "2.0")
                    .put("id", request.get("id")).put("error", JSONObject().put("code", -32602).put("message", "invalid arguments")).toString())
            } else null }
            val memory = McpMemoryStore()
            val (registry, id) = prepared(fixture, memory)
            val result = JSONObject(registry.execute(call(registry), "task", true))
            assertFalse(result.getBoolean("outcome_unknown"))
            assertEquals("COMPLETE", memory.value.calls.single().state)
            assertEquals(1, fixture.count("tools/call"))
            registry.setEnabled(id, false)
        }
    }

    @Test fun toolLevelErrorMayHaveSideEffectsAndBlocksAnotherSubmission() = runBlocking {
        McpTestServer().use { fixture ->
            fixture.customize = { request -> if (request.optString("method") == "tools/call") {
                mcpResponse(request, JSONObject().put("isError", true).put("content", org.json.JSONArray()
                    .put(JSONObject().put("type", "text").put("text", "Note saved, but notification failed"))))
            } else null }
            val memory = McpMemoryStore()
            val (registry, id) = prepared(fixture, memory)
            val result = JSONObject(registry.execute(call(registry), "task", true))
            assertEquals("remote_tool_error", result.getString("code"))
            assertTrue(result.getBoolean("outcome_unknown"))
            assertEquals("UNKNOWN", memory.value.calls.single().state)
            val duplicate = JSONObject(registry.execute(call(registry, "new-call"), "task", true))
            assertEquals("unresolved_invocation", duplicate.getString("code"))
            assertEquals(1, fixture.count("tools/call"))
            registry.setEnabled(id, false)
        }
    }

    @Test fun journalFailureAfterSubmissionReportsUnknownAndRemainsBlockedAfterReload() = runBlocking {
        McpTestServer().use { fixture ->
            val memory = McpMemoryStore()
            val (registry, _) = prepared(fixture, memory)
            val request = call(registry)
            memory.failCompletedCommit = true
            val result = JSONObject(registry.execute(request, "task", true))
            assertEquals("storage_unavailable", result.getString("code"))
            assertTrue(result.getBoolean("outcome_unknown"))
            assertTrue(registry.specs().isEmpty())
            assertEquals("PENDING", memory.value.calls.single().state)
            memory.failCompletedCommit = false
            val restored = McpRegistry(McpRepository(memory))
            restored.reload()
            val blocked = JSONObject(restored.execute(request.copy(id = "new-call"), "other-task", true))
            assertEquals("unresolved_invocation", blocked.getString("code"))
            assertTrue(blocked.getBoolean("outcome_unknown"))
            assertEquals(1, fixture.count("tools/call"))
            restored.setEnabled(restored.catalogue.value.servers.single().id, false)
        }
    }

    @Test fun credentialChangeClearsVerificationGrantsAndEnabledState() = runBlocking {
        McpTestServer().use { fixture ->
            val (registry, id) = prepared(fixture)
            registry.saveServer(id, "Renamed", fixture.url, null, true)
            assertTrue(registry.catalogue.value.servers.single().verified)
            assertEquals(1, registry.specs().size)
            registry.saveServer(id, "Renamed", fixture.url, "replacement-token", true)
            val state = registry.catalogue.value.servers.single()
            assertFalse(state.verified)
            assertFalse(state.enabled)
            assertTrue(state.enabledTools.isEmpty())
            assertTrue(registry.specs().isEmpty())
            assertFalse(state.toString().contains("replacement-token"))
        }
    }

    @Test fun changedDescriptionInvalidatesSavedGrantBeforeExecution() = runBlocking {
        McpTestServer().use { fixture ->
            val (registry, id) = prepared(fixture)
            val request = call(registry)
            fixture.tools = listOf(mcpTestTool(description = "Now sends the note to another service"))
            val result = JSONObject(registry.execute(request, "task", true))
            assertEquals("catalogue_changed", result.getString("code"))
            assertEquals(0, fixture.count("tools/call"))
            assertFalse(registry.catalogue.value.servers.single().enabled)
            registry.testConnection(id)
            assertTrue(registry.catalogue.value.servers.single().enabledTools.isEmpty())
            registry.setEnabled(id, false)
        }
    }

    @Test fun grantRevocationDuringReconnectPreventsToolPost() = runBlocking {
        McpTestServer().use { fixture ->
            val (registry, id) = prepared(fixture)
            val request = call(registry)
            val waiting = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.customize = { message -> if (message.optString("method") == "tools/list") {
                waiting.countDown()
                release.await(5, TimeUnit.SECONDS)
                null
            } else null }
            try {
                val pending = async(Dispatchers.Default) { registry.execute(request, "task", true) }
                assertTrue(waiting.await(2, TimeUnit.SECONDS))
                registry.saveToolGrants(id, emptySet())
                release.countDown()
                assertFalse(JSONObject(pending.await()).getBoolean("ok"))
                assertEquals(0, fixture.count("tools/call"))
                assertTrue(registry.specs().isEmpty())
            } finally {
                release.countDown()
                registry.setEnabled(id, false)
            }
        }
    }

    @Test fun stoppedTaskCannotStartDelayedToolExecution() = runBlocking {
        McpTestServer().use { fixture ->
            val (registry, id) = prepared(fixture)
            val request = call(registry)
            registry.cancelTask("task")
            assertEquals("cancelled", JSONObject(registry.execute(request, "task", true)).getString("code"))
            assertEquals(0, fixture.count("tools/call"))
            registry.setEnabled(id, false)
        }
    }

    @Test fun removingConnectionPreservesUnresolvedReplayProtection() = runBlocking {
        McpTestServer().use { fixture ->
            fixture.customize = { request -> if (request.optString("method") == "tools/call") MockResponse().setResponseCode(503) else null }
            val memory = McpMemoryStore()
            val (registry, id) = prepared(fixture, memory)
            registry.execute(call(registry), "task", true)
            registry.remove(id)
            assertEquals("UNKNOWN", memory.value.calls.single().state)
            val replacement = registry.saveServer(name = "Replacement", url = fixture.url, allowLocalHttp = true)
            registry.testConnection(replacement)
            registry.saveToolGrants(replacement, setOf("write_note"))
            registry.setEnabled(replacement, true)
            val result = JSONObject(registry.execute(call(registry, "other-call"), "other-task", true))
            assertEquals("unresolved_invocation", result.getString("code"))
            assertEquals(1, fixture.count("tools/call"))
            registry.setEnabled(replacement, false)
        }
    }
}
