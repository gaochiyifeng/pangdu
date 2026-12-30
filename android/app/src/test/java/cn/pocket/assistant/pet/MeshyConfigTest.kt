package cn.pocket.assistant.pet

import org.junit.Assert.*
import org.junit.Test

class MeshyConfigTest {
    @Test fun `full versioned prefix is not duplicated`() {
        val api = MeshyClient()
        val plain = PetGenerationConfig(url = "https://example.test", key = "test-key")
        val versioned = plain.copy(url = "https://example.test/openapi/v1/")
        assertEquals(api.endpoint(plain, "rigging"), api.endpoint(versioned, "rigging"))
    }
    @Test fun `credential URLs cleartext and query keys are rejected`() {
        val api = MeshyClient()
        for (url in listOf("http://example.test", "https://key@example.test", "https://example.test?key=test", "https://example.test/#token"))
            assertThrows(IllegalArgumentException::class.java) { api.validate(PetGenerationConfig(url = url, key = "test-key")) }
    }
}
