package cn.pocket.assistant

import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.Protocol
import org.junit.Assert.*
import org.junit.Test

class VendorEditorSafetyTest {
    @Test fun unverifiedLegacyCopiesNeverEnterTheKeyEditor() {
        val connection = Connection("ext_openrouter_123", "openrouter", "historical", "https://openrouter.ai/api/v1", "old-code", Protocol.CHAT_COMPLETIONS)
        assertFalse(SavedConnection(connection).showInVendorEditor())
        assertTrue(SavedConnection(connection, listOf(cn.pocket.assistant.core.ModelInfo("m", "M")), "m").showInVendorEditor())
        assertTrue(SavedConnection(connection.copy(id = "normal")).showInVendorEditor())
    }

    @Test fun callbackUrlsAndQueryParametersAreNotApiKeys() {
        listOf(" https://example.invalid/cb?code=test ", "http://127.0.0.1:18765/oauth/callback?code=x",
            "APP://return?code=one", "HTTPS%3A%2F%2Fexample.invalid%2Freturn%3Fcode%3Dx",
            "?code=synthetic&state=one", "code%3Dvalue%26state%3Dother", "#access_token=value",
            "refresh_token=fake", "id_token=fake", "copy https://example.invalid/redirect").forEach {
            assertTrue(looksLikeAuthorizationReply(it))
        }
        listOf("", "synthetic-token-42", "sk-or-v1-" + "a".repeat(64), "model.code.fake", "abc+def/gh==").forEach {
            assertFalse(looksLikeAuthorizationReply(it))
        }
    }

    @Test fun aGrantedKeyCanOnlyBeEditedOnItsOfficialConnection() {
        val grant = Connection("or_grant_sample", "openrouter", "synthetic", "https://openrouter.ai/api/v1",
            "sk-or-v1-" + "a".repeat(64), Protocol.CHAT_COMPLETIONS)
        assertTrue(grant.validEditorTarget())
        assertFalse(grant.copy(baseUrl = "https://relay.invalid/v1").validEditorTarget())
        assertFalse(grant.copy(baseUrl = "https://openrouter.ai/api/v1/other").validEditorTarget())
        assertFalse(grant.copy(modelsPath = "https://other.invalid/models").validEditorTarget())
        assertFalse(grant.copy(platformId = "openai").validEditorTarget())
        assertFalse(grant.copy(protocol = Protocol.RESPONSES).validEditorTarget())
        assertFalse(grant.copy(apiKey = "callback?code=synthetic").validEditorTarget())
        assertTrue(grant.copy(id = "manual", baseUrl = "https://relay.invalid/v1", apiKey = "manual-key").validEditorTarget())
    }
}
