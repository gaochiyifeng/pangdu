package cn.pocket.assistant.integrations

import org.junit.Assert.*
import org.junit.Test

class IntegrationModelsTest {
    private fun connection() = IntegrationConnection(id = "test-connection", platformId = "feishu", label = "我的飞书",
        fields = mapOf("app_id" to "cli_test", "app_secret" to "secret-canary"))

    @Test fun directoryContainsUniquePlatformsAndOfficialHttpsTutorials() {
        val entries = IntegrationCatalog.platforms
        assertEquals(11, entries.size)
        assertEquals(entries.size, entries.map { it.id }.distinct().size)
        assertTrue(entries.all { it.tutorialUrl.startsWith("https://") && it.steps.isNotEmpty() })
        assertEquals(setOf("feishu", "telegram"), entries.filter { it.credentialTestAvailable }.map { it.id }.toSet())
        assertEquals("weixin", IntegrationCatalog.search("微信官方").single().id)
    }

    @Test fun incompleteDraftCanBeStoredButCannotBeTested() {
        val config = connection().copy(fields = mapOf("app_id" to "cli_test"))
        assertEquals(IntegrationCredentialState.UNCONFIGURED, IntegrationValidation.normalize(config).credentialState())
        assertThrows(IntegrationException::class.java) { IntegrationValidation.normalize(config, requireComplete = true) }
    }

    @Test fun changingAnyFieldInvalidatesPriorVerification() {
        val config = connection()
        val checked = config.verified(IntegrationVerification("feishu", config.fingerprint(), "应用有效"), 100)
        assertEquals(IntegrationCredentialState.VERIFIED, checked.credentialState())
        val updated = checked.edited("新名字", checked.fields)
        assertEquals(IntegrationCredentialState.SAVED, updated.credentialState())
        assertEquals(0L, updated.verifiedAt)
        val copied = checked.copy(fields = checked.fields + ("app_secret" to "replacement"))
        assertEquals(IntegrationCredentialState.SAVED, copied.credentialState())
        assertEquals(0L, IntegrationValidation.normalize(copied).verifiedAt)
    }

    @Test fun verificationCannotBeAppliedToAnotherConfiguration() {
        val config = connection()
        assertThrows(IllegalArgumentException::class.java) { config.verified(IntegrationVerification("telegram", config.fingerprint(), "wrong")) }
        assertThrows(IllegalArgumentException::class.java) { config.verified(IntegrationVerification("feishu", "old-fingerprint", "wrong")) }
    }

    @Test fun reservedTemplateCannotBeMarkedVerified() {
        val config = IntegrationConnection(platformId = "qq", label = "QQ", fields = mapOf("app_id" to "123", "app_secret" to "s"))
        assertThrows(IllegalArgumentException::class.java) { config.verified(IntegrationVerification("qq", config.fingerprint(), "wrong")) }
    }

    @Test fun encryptedPayloadRoundTripPreservesIndependentAccounts() {
        val a = connection()
        val b = a.copy(id = "second", label = "另一工作区", fields = a.fields + ("app_id" to "cli_second"))
        val restored = IntegrationCodec.decode(IntegrationCodec.encode(listOf(a, b)))
        assertEquals(listOf(a, b), restored)
        assertFalse(a.toString().contains("secret-canary"))
        assertFalse(a.toString().contains("cli_test"))
    }

    @Test fun unknownFieldsAreNotSilentlySaved() {
        assertThrows(IntegrationException::class.java) { IntegrationValidation.normalize(connection().copy(fields = mapOf("model_api_key" to "private"))) }
    }

    @Test fun gatewayAddressRequiresHttpsAndNoEmbeddedCredentials() {
        val config = IntegrationConnection(platformId = "weixin", label = "微信")
        listOf("http://example.com", "https://user:secret@example.com", "https://example.com/?token=secret", "https://example.com/#secret").forEach { url ->
            assertThrows(IntegrationException::class.java) { IntegrationValidation.normalize(config.copy(fields = mapOf("gateway_url" to url))) }
        }
        assertEquals("https://example.com/messages", IntegrationValidation.normalize(config.copy(fields = mapOf("gateway_url" to "https://example.com/messages"))).fields["gateway_url"])
    }

    @Test fun duplicateIdsAndOversizedListsAreRejected() {
        val config = connection()
        assertThrows(IllegalArgumentException::class.java) { IntegrationCodec.encode(listOf(config, config)) }
        assertThrows(IllegalArgumentException::class.java) { IntegrationCodec.encode((0..32).map { config.copy(id = "test-$it") }) }
    }

    @Test fun jsonTamperingDoesNotRetainVerificationForChangedSecret() {
        val config = connection()
        val checked = config.verified(IntegrationVerification("feishu", config.fingerprint(), "应用有效"), 100)
        val json = IntegrationCodec.encode(listOf(checked)).replace("secret-canary", "other-secret")
        val loaded = IntegrationCodec.decode(json).single()
        assertEquals(IntegrationCredentialState.SAVED, loaded.credentialState())
        assertEquals("", loaded.verifiedDetail)
    }

    @Test fun fieldLengthAndControlCharactersAreRejectedWithoutEchoingSecret() {
        val secret = "canary\nsecret"
        val e = assertThrows(IntegrationException::class.java) { IntegrationValidation.normalize(connection().copy(fields = mapOf("app_secret" to secret))) }
        assertFalse(e.message.orEmpty().contains("canary"))
        assertThrows(IntegrationException::class.java) { IntegrationValidation.normalize(connection().copy(fields = mapOf("app_secret" to "x".repeat(4097)))) }
    }
}
