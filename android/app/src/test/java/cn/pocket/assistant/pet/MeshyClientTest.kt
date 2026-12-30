package cn.pocket.assistant.pet

import kotlinx.coroutines.test.runTest
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections

class MeshyClientTest {
    @Test fun `generation uses reference images and asset download never receives API credentials`() = runTest {
        val requests = Collections.synchronizedList(mutableListOf<Request>())
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request(); requests.add(request)
            Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .body(if (request.url.host == "assets.example") byteArrayOf(1,2,3).toResponseBody() else """{"result":"task-1"}""".toResponseBody("application/json".toMediaType())).build()
        }.build()
        val api = MeshyClient(client)
        val config = PetGenerationConfig(url = "https://api.example", key = "private-test-key")
        assertEquals("task-1", api.createModel(config, listOf("data:image/jpeg;base64,AA==")))
        assertEquals("Bearer private-test-key", requests[0].header("Authorization"))
        val buffer = Buffer(); requests[0].body!!.writeTo(buffer); val body = JSONObject(buffer.readUtf8())
        assertEquals(1, body.getJSONArray("image_urls").length())
        assertEquals("a-pose", body.getString("pose_mode"))
        assertTrue(body.getBoolean("should_texture"))
        api.createRig(config, "task-1")
        assertTrue(requests[1].url.encodedPath.endsWith("/rigging"))
        api.download("https://assets.example/model.glb?signature=opaque")
        assertNull(requests[2].header("Authorization"))
    }
    @Test fun `unsupported number of references fails before network submission`() = runTest {
        val api = MeshyClient(); val config = PetGenerationConfig(url = "https://api.example", key = "test-key")
        try { api.createModel(config, List(5) { "data:image/png;base64,AA==" }); fail("expected reference bound") }
        catch (_: IllegalArgumentException) { }
    }
}
