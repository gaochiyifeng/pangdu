package cn.pocket.assistant.auth.external

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64

class ExternalAccountTest {

    @Test
    fun testPkceCodeVerifierAndChallenge() {
        val verifier = OAuthPkceHelper.generateCodeVerifier(64)
        assertEquals(64, verifier.length)
        // Verify only url-safe base64 characters
        assertTrue(verifier.all { it.isLetterOrDigit() || it == '-' || it == '_' })

        val challenge = OAuthPkceHelper.generateCodeChallenge(verifier)
        assertNotNull(challenge)
        assertTrue(challenge.isNotEmpty())
        assertFalse("Challenge should not contain padding", challenge.contains("="))

        // Recompute manually and check equality
        val digest = MessageDigest.getInstance("SHA-256")
        val expected = Base64.getUrlEncoder().withoutPadding().encodeToString(
            digest.digest(verifier.toByteArray(Charsets.US_ASCII))
        )
        assertEquals(expected, challenge)
    }

    @Test
    fun testAuthorizationUrlBuilding() {
        val authUrl = OAuthPkceHelper.buildAuthorizationUrl(
            authEndpoint = "https://auth.openai.com/oauth/authorize",
            clientId = "test-client-123",
            redirectUri = "http://localhost:8080/callback",
            scope = "openid profile email model.request",
            state = "state-xyz",
            codeChallenge = "challenge-abc"
        )

        assertTrue(authUrl.startsWith("https://auth.openai.com/oauth/authorize?"))
        assertTrue(authUrl.contains("response_type=code"))
        assertTrue(authUrl.contains("client_id=test-client-123"))
        assertTrue(authUrl.contains("redirect_uri=http%3A%2F%2Flocalhost%3A8080%2Fcallback"))
        assertTrue(authUrl.contains("code_challenge_method=S256"))
        assertTrue(authUrl.contains("code_challenge=challenge-abc"))
        assertTrue(authUrl.contains("state=state-xyz"))
    }

    @Test
    fun testExternalAccountSerializationAndExpiry() {
        val now = 1000000000L
        val account = ExternalAccount(
            id = "acc_test01",
            provider = ExternalProvider.CHATGPT,
            accountName = "My OpenAI Account",
            accessToken = "sk-proj-token123",
            refreshToken = "rt-token456",
            expiresAt = now + 3600 * 1000L,
            customBaseUrl = null,
            isActive = true
        )

        // Expiry check
        assertFalse(account.isExpiredAt(now))
        assertTrue(account.isExpiredAt(now + 3601 * 1000L))

        // JSON Round-trip
        val json = account.toJson()
        val parsed = ExternalAccount.fromJson(json)

        assertEquals(account.id, parsed.id)
        assertEquals(account.provider, parsed.provider)
        assertEquals(account.accountName, parsed.accountName)
        assertEquals(account.accessToken, parsed.accessToken)
        assertEquals(account.refreshToken, parsed.refreshToken)
        assertEquals(account.expiresAt, parsed.expiresAt)
        assertEquals(account.isActive, parsed.isActive)
    }

    @Test
    fun testProviderFromId() {
        assertEquals(ExternalProvider.CHATGPT, ExternalProvider.fromId("chatgpt"))
        assertEquals(ExternalProvider.OPENROUTER, ExternalProvider.fromId("openrouter"))
        assertEquals(ExternalProvider.XAI, ExternalProvider.fromId("xai"))
        assertEquals(null, ExternalProvider.fromId("unknown_provider"))
    }
}
