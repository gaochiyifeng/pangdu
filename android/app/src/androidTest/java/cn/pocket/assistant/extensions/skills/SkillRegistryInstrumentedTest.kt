package cn.pocket.assistant.extensions.skills

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import cn.pocket.assistant.core.ToolCall
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class SkillRegistryInstrumentedTest {
    @Test fun importEnableReadAndRevokeUseTheActualRegistry() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val registry = SkillRegistry.get(context)
        val name = "test-skill-" + java.util.UUID.randomUUID().toString().replace("-", "").take(12)
        val source = File(context.cacheDir, "$name.md")
        source.writeText("---\nname: $name\ndescription: 用于隔离测试的文本技能\n---\n" + "先说明依据。".repeat(5000) + "END-MARKER")
        try {
            registry.import(Uri.fromFile(source))
            val call = ToolCall("test", "read_skill", JSONObject().put("name", name).toString())
            assertFalse(JSONObject(registry.execute(call)).getBoolean("ok"))
            registry.enable(name, true)
            assertTrue(registry.prompt().contains(name))
            val first = JSONObject(registry.execute(call))
            assertTrue(first.getBoolean("ok")); assertTrue(first.getBoolean("truncated"))
            val next = ToolCall("next", "read_skill", JSONObject().put("name", name).put("offset", first.getInt("nextOffset")).toString())
            assertTrue(JSONObject(registry.execute(next)).getString("content").endsWith("END-MARKER"))
            registry.enable(name, false)
            assertFalse(JSONObject(registry.execute(call)).getBoolean("ok"))
        } finally { registry.remove(name); source.delete() }
    }
}
