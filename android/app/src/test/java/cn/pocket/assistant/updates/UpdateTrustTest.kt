package cn.pocket.assistant.updates

import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

class UpdateTrustTest {
    // RFC 8032 7.1 test vector 1. Public verification data only.
    private val key = "11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo="
    private val signature = "5VZDAMNgrHKQhuLMgG6CioSHfx645dl02HPgZSJJAVVfuIIVkKM7rMYeOXAc+bRr0lv18FlbviRlUUFDjnoQCw=="
    private val proof = UpdateProof("stable", "vector", 1700000000, 1700604800, signature)
    private val manifest = UpdateManifest("cn.pocket.assistant", 14, "0.014", 31,
        "https://example.org/updates/stable/apks/pangdu-14.apk", "a".repeat(64), 72L, "胖嘟\n一二", proof)
    private val feed = "https://example.org/updates/stable/latest.json"
    private val trust = UpdateTrust(feed, "vector", key) { 1700000000 }

    @Test fun publishedEd25519Vector() {
        assertTrue(UpdateTrust.verifyEd25519(key, byteArrayOf(), signature))
        assertFalse(UpdateTrust.verifyEd25519(key, byteArrayOf(0), signature))
        assertFalse(UpdateTrust.verifyEd25519(key, byteArrayOf(), signature.dropLast(1)))
        assertFalse(UpdateTrust.verifyEd25519("broken", byteArrayOf(), signature))
    }

    @Test fun canonicalUtf8PayloadMatchesOfflineTool() {
        val serialized = manifest.toJson().toString()
        val parsed = UpdateRules.parse(serialized, UpdateUrlPolicy())
        assertEquals(manifest, parsed)
        assertEquals("40a72f7d91b31d94d5108568591d498d288f5ddb4c3ab2c9de2b9429427cd6c7",
            MessageDigest.getInstance("SHA-256").digest(proof.payload(parsed)).hex())
        assertThrows(UpdateException::class.java) {
            UpdateRules.parse(manifest.toJson().put("extra", true).toString(), UpdateUrlPolicy())
        }
    }

    @Test fun untrustedManifestsAreRejected() {
        fun reject(m: UpdateManifest, code: String) {
            assertEquals(code, assertThrows(UpdateException::class.java) { trust.verify(m) }.code)
        }
        reject(manifest.copy(proof = null), "unsigned_manifest")
        reject(manifest.copy(proof = proof.copy(channel = "test")), "wrong_channel")
        reject(manifest.copy(proof = proof.copy(keyId = "other")), "wrong_channel")
        reject(manifest.copy(proof = proof.copy(expiresAt = 1700000000)), "manifest_expired")
        reject(manifest.copy(proof = proof.copy(issuedAt = 1700000301)), "manifest_expired")
        reject(manifest.copy(proof = proof.copy(expiresAt = 1702678401)), "manifest_expired")
        reject(manifest.copy(apkUrl = "https://elsewhere.example/pangdu-14.apk"), "wrong_origin")
        reject(manifest, "invalid_signature")
        assertEquals("wrong_feed", assertThrows(UpdateException::class.java) { trust.checkFeed("https://example.org/legacy") }.code)
        assertEquals("update_unconfigured", assertThrows(UpdateException::class.java) {
            UpdateTrust(feed, "", "").checkFeed(feed)
        }.code)
    }
}
