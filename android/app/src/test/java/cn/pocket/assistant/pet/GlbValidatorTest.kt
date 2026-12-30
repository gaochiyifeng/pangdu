package cn.pocket.assistant.pet

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GlbValidatorTest {
    private fun source() = JSONObject("""{"asset":{"version":"2.0"},"buffers":[{"byteLength":4}],"meshes":[{"primitives":[]}],"animations":[{"channels":[{}],"samplers":[{}]}]}""")
    private fun glb(json: JSONObject): ByteArray {
        val content = json.toString().toByteArray(); val padded = (content.size + 3) / 4 * 4
        val b = ByteBuffer.allocate(20 + padded + 12).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0x46546C67).putInt(2).putInt(b.capacity()).putInt(padded).putInt(0x4E4F534A).put(content)
        while (b.position() < 20 + padded) b.put(32)
        b.putInt(4).putInt(0x004E4942).putInt(0)
        return b.array()
    }
    @Test fun `embedded animated asset passes bounded container checks`() { assertEquals(1, GlbValidator.validate(glb(source())).animationCount) }
    @Test fun `remote image and buffer references are refused before renderer sees them`() {
        for (group in listOf("images", "buffers")) {
            val json = source().put(group, JSONArray().put(JSONObject().put("uri", "https://other.example/secret").put("byteLength", 4)))
            assertThrows(IllegalArgumentException::class.java) { GlbValidator.validate(glb(json)) }
        }
    }
    @Test fun `static assets do not masquerade as walking pets`() {
        assertThrows(IllegalArgumentException::class.java) { GlbValidator.validate(glb(source().put("animations", JSONArray()))) }
        assertThrows(IllegalArgumentException::class.java) { GlbValidator.validate(glb(source().put("animations", JSONArray().put(JSONObject())))) }
    }
    @Test fun `invalid lengths compressed assets and unreasonable geometry are refused`() {
        val bytes = glb(source()); bytes[8] = 0
        assertThrows(IllegalArgumentException::class.java) { GlbValidator.validate(bytes) }
        assertThrows(IllegalArgumentException::class.java) { GlbValidator.validate(glb(source().put("extensionsRequired", JSONArray(listOf("KHR_draco_mesh_compression"))))) }
        assertThrows(IllegalArgumentException::class.java) { GlbValidator.validate(glb(source().put("accessors", JSONArray().put(JSONObject().put("count", 2_000_000))))) }
        assertThrows(IllegalArgumentException::class.java) { GlbValidator.validate(glb(source().put("bufferViews", JSONArray().put(JSONObject().put("buffer", 0).put("byteLength", 8))))) }
    }
    @Test fun `cyclic node graphs cannot reach the renderer`() {
        val nodes = JSONArray().put(JSONObject().put("children", JSONArray(listOf(1)))).put(JSONObject().put("children", JSONArray(listOf(0))))
        assertThrows(IllegalArgumentException::class.java) { GlbValidator.validate(glb(source().put("nodes", nodes))) }
    }
}
