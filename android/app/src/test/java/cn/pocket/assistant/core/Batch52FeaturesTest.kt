package cn.pocket.assistant.core

import cn.pocket.assistant.context.ContextBudget
import cn.pocket.assistant.context.ContextEstimate
import cn.pocket.assistant.context.ContextOptions
import cn.pocket.assistant.extensions.skills.SkillPackages
import cn.pocket.assistant.extensions.skills.SkillRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class Batch52FeaturesTest {
    @Test
    fun newestModelsSortFirstAcrossFamiliesAndRespectSelection() {
        val models = listOf(
            ModelInfo("gpt-3.5-turbo", "GPT-3.5 Turbo"),
            ModelInfo("text-embedding-3-large", "Embedding 3 Large"),
            ModelInfo("gpt-4o", "GPT-4o"),
            ModelInfo("gpt-5.4", "GPT-5.4"),
            ModelInfo("gpt-5.2", "GPT-5.2"),
            ModelInfo("claude-3-5-sonnet-20241022", "Claude 3.5 Sonnet"),
            ModelInfo("claude-opus-4-6", "Claude Opus 4.6"),
            ModelInfo("gemini-1.5-pro", "Gemini 1.5 Pro"),
            ModelInfo("gemini-3.0-pro", "Gemini 3.0 Pro"),
            ModelInfo("gpt-4.1-mini", "GPT-4.1 Mini")
        )
        val sorted = ModelSorting.sortNewestFirst(models)
        val ids = sorted.map { it.id }
        assertTrue("gpt-5.4 should rank above gpt-5.2: $ids", ids.indexOf("gpt-5.4") < ids.indexOf("gpt-5.2"))
        assertTrue("gpt-5.2 should rank above gpt-4o: $ids", ids.indexOf("gpt-5.2") < ids.indexOf("gpt-4o"))
        assertTrue("gpt-4o should rank above gpt-3.5-turbo: $ids", ids.indexOf("gpt-4o") < ids.indexOf("gpt-3.5-turbo"))
        assertTrue("claude-opus-4-6 should rank above claude-3-5-sonnet: $ids", ids.indexOf("claude-opus-4-6") < ids.indexOf("claude-3-5-sonnet-20241022"))
        assertTrue("gemini-3.0-pro should rank above gemini-1.5-pro: $ids", ids.indexOf("gemini-3.0-pro") < ids.indexOf("gemini-1.5-pro"))
        assertEquals("Embedding model should sort last", "text-embedding-3-large", ids.last())

        val withPinned = ModelSorting.sortNewestFirst(models, selectedId = "gpt-4o")
        assertEquals("Pinned selected model stays first", "gpt-4o", withPinned.first().id)
    }

    @Test
    fun realisticTokenEstimateAvoidsUtf8ByteInflation() {
        val chinese = "你好，请问你能帮我连接电脑并查看今天的工作目录吗？"
        val utf8Bytes = ContextEstimate.text(chinese)
        val approx = ContextEstimate.approxTokens(chinese)
        assertTrue("UTF-8 bytes ($utf8Bytes) should exceed approx tokens ($approx)", approx < utf8Bytes)
        assertTrue("Approx tokens ($approx) should be realistic for ${chinese.length} chars", approx in 20..40)

        val jsonSchema = """{"type":"object","properties":{"query":{"type":"string","description":"Search query string for web lookup"}},"required":["query"]}"""
        val jsonApprox = ContextEstimate.approxTokens(jsonSchema)
        assertTrue("JSON schema approx ($jsonApprox) should be much smaller than bytes (${jsonSchema.length})", jsonApprox in 25..55)

        val conn = Connection("c1", "openai", "Relay", "https://example.com/v1", "key", Protocol.RESPONSES, maxOutputTokens = 4096)
        val plan = ContextBudget.resolve(conn, ModelInfo("codex-auto-review", "Codex Auto Review"), ContextOptions(200_000))
        assertEquals(200_000, plan.contextWindow)
        assertTrue("Usable input budget should exceed 170K, got ${plan.inputBudget}", plan.inputBudget > 170_000)
    }

    @Test
    fun builtInSkillsAndGitHubUrlNormalizationWork() {
        assertTrue(SkillRegistry.BUILT_IN_SKILLS.size >= 5)
        for (item in SkillRegistry.BUILT_IN_SKILLS) {
            val parsed = SkillPackages.import(item.markdown.toByteArray(Charsets.UTF_8))
            assertEquals(item.name, parsed.name)
            assertTrue(parsed.instructions.isNotBlank())
        }
        assertEquals(
            "https://raw.githubusercontent.com/org/repo/main/skills/foo/SKILL.md",
            SkillRegistry.normalizeSkillUrl("https://github.com/org/repo/blob/main/skills/foo/SKILL.md")
        )
        assertEquals(
            "https://raw.githubusercontent.com/org/repo/main/skills/foo/SKILL.md",
            SkillRegistry.normalizeSkillUrl("https://github.com/org/repo/tree/main/skills/foo")
        )
        assertThrows(IllegalArgumentException::class.java) {
            SkillRegistry.normalizeSkillUrl("http://example.com/SKILL.md")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SkillRegistry.normalizeSkillUrl("https://127.0.0.1/SKILL.md")
        }
    }

    @Test
    fun fourTabNavigationSwitchPreservesChatRoot() {
        val nav0 = cn.pocket.assistant.NavigationHistory()
        assertEquals("chat", nav0.current)
        val nav1 = nav0.switchTab("devices")
        assertEquals(listOf("chat", "devices"), nav1.pages)
        val nav2 = nav1.open("permissions")
        assertEquals(listOf("chat", "devices", "permissions"), nav2.pages)
        val nav3 = nav2.switchTab("extensions")
        assertEquals(listOf("chat", "extensions"), nav3.pages)
        val nav4 = nav3.back()
        assertEquals(listOf("chat"), nav4.pages)
        assertEquals(listOf("chat"), nav3.switchTab("chat").pages)
    }
}
