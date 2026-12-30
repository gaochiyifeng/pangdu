package cn.pocket.assistant.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemorySystemTest {

    @Test
    fun testToGramsChineseAndEnglish() {
        val text = "生椰拿铁 coffee 100"
        val grams = toGrams(text)
        // Chinese 2-grams: "生椰 椰拿 拿铁", English: "coffee", Digits: "100"
        assertTrue(grams.contains("生椰"))
        assertTrue(grams.contains("椰拿"))
        assertTrue(grams.contains("拿铁"))
        assertTrue(grams.contains("coffee"))
        assertTrue(grams.contains("100"))
    }

    @Test
    fun testJaccardSimilarity() {
        val g1 = toGrams("很喜欢喝生椰拿铁")
        val g2 = toGrams("非常喜欢喝生椰拿铁")
        val sim = calculateJaccardSimilarity(g1, g2)
        assertTrue("High similarity expected for nearly identical phrases, got $sim", sim > 0.6f)

        val g3 = toGrams("明天要考大学英语四级")
        val simDiff = calculateJaccardSimilarity(g1, g3)
        assertTrue("Zero or very low similarity expected for unrelated phrases, got $simDiff", simDiff < 0.2f)
    }

    @Test
    fun testMemoryScoringFormula() {
        val now = 1000000000L
        val itemRelevant = MemoryItem(
            id = "1",
            kind = MemoryKind.PREFERENCE,
            content = "生椰拿铁",
            importance = 5,
            pinned = true,
            createdAt = now,
            lastUsedAt = now
        )
        val score = calculateMemoryScore(toGrams("生椰拿铁"), itemRelevant, now)
        // 0.6 (text) + 0.2 (importance 5/5) + 0.1 (recency 0 days) + 0.1 (pinned) = 1.0
        assertEquals(1.0f, score, 0.05f)

        val itemUnrelated = MemoryItem(
            id = "2",
            kind = MemoryKind.FACT,
            content = "北京天气晴朗",
            importance = 1,
            pinned = false,
            createdAt = now - (90L * 24 * 3600 * 1000),
            lastUsedAt = now - (90L * 24 * 3600 * 1000)
        )
        val scoreLow = calculateMemoryScore(toGrams("生椰拿铁"), itemUnrelated, now)
        assertTrue("Score for unrelated and old memory should be low, got $scoreLow", scoreLow < 0.2f)
    }

    @Test
    fun testSensitiveInfoFilter() {
        // ID card
        assertTrue(MemoryExtractor.containsSensitiveInfo("我的身份证号是 110101199003072345"))
        // Bank card
        assertTrue(MemoryExtractor.containsSensitiveInfo("转账到银行卡 6222021234567890123"))
        // Phone number
        assertTrue(MemoryExtractor.containsSensitiveInfo("请联系我的手机 13800138000"))
        // Password
        assertTrue(MemoryExtractor.containsSensitiveInfo("我的wifi密码: secret123"))

        // Normal text should not trigger
        assertFalse(MemoryExtractor.containsSensitiveInfo("主人喜欢喝生椰拿铁加双倍浓缩"))
        assertFalse(MemoryExtractor.containsSensitiveInfo("周五下午两点有项目汇报评审"))
    }

    @Test
    fun testParseModelOutputAndReplaces() {
        val jsonOutput = """
        {
          "memories": [
            {
              "kind": "event",
              "content": "周五下午有英语考试",
              "event_date": "2026-11-20",
              "importance": 4,
              "replaces": "mem_old_exam_1"
            },
            {
              "kind": "preference",
              "content": "密码是: 123456",
              "importance": 5
            }
          ],
          "relationship": {
            "closeness_delta": 2,
            "note": "今天聊天很愉快"
          }
        }
        """
        val result = MemoryExtractor.parseModelOutput(jsonOutput)
        // Sensitive password should be filtered out
        assertEquals(1, result.items.size)
        assertEquals("周五下午有英语考试", result.items[0].content)
        assertEquals("2026-11-20", result.items[0].eventDate)
        assertEquals(listOf("mem_old_exam_1"), result.replacedIds)
        assertEquals(2, result.closenessDelta)
        assertEquals("今天聊天很愉快", result.relationshipNote)
    }

    @Test
    fun testMemoryContextBuilder() {
        val input = MemoryContextBuilder.MemoryContextInput(
            characterName = "胖嘟狗",
            relationship = RelationshipState("dog", closeness = 65, stage = "亲近", nicknameForUser = "弟弟"),
            profileAndPreferences = listOf(MemoryItem("p1", MemoryKind.PREFERENCE, "不吃香菜")),
            dailyDigests = listOf(DailyDigest("2026-11-16", "完成了周报整理工作")),
            relevantMemories = listOf(MemoryItem("r1", MemoryKind.EVENT, "周三去医院复查", eventDate = "2026-11-18")),
            isTaskMode = false
        )
        val prompt = MemoryContextBuilder.build(input)
        assertTrue(prompt.contains("【主人的核心资料与偏好】"))
        assertTrue(prompt.contains("- 不吃香菜"))
        assertTrue(prompt.contains("【你是谁】"))
        assertTrue(prompt.contains("称呼主人为：弟弟"))
        assertTrue(prompt.contains("亲近"))
        assertTrue(prompt.contains("【最近几天在忙什么】"))
        assertTrue(prompt.contains("2026-11-16：完成了周报整理工作"))
        assertTrue(prompt.contains("【可能有关的记忆】"))
        assertTrue(prompt.contains("周三去医院复查 (2026-11-18)"))

        // Task mode test: must omit relationship and recent digests to preserve execution context
        val taskInput = input.copy(isTaskMode = true)
        val taskPrompt = MemoryContextBuilder.build(taskInput)
        assertTrue(taskPrompt.contains("【主人的核心资料与偏好】"))
        assertFalse(taskPrompt.contains("【你是谁】"))
        assertFalse(taskPrompt.contains("【你和主人的关系】"))
        assertFalse(taskPrompt.contains("【最近几天在忙什么】"))
    }

    @Test
    fun testNightlyOrganizerCooldownAndEventElevation() {
        val now = 2000000000L
        val oldTimestamp = now - (95L * 24 * 3600 * 1000) // 95 days ago

        val coldItem = MemoryItem("c1", MemoryKind.FACT, "今天吃了苹果", importance = 1, pinned = false, createdAt = oldTimestamp, lastUsedAt = oldTimestamp)
        val pinnedItem = MemoryItem("p1", MemoryKind.FACT, "重要备忘录", importance = 1, pinned = true, createdAt = oldTimestamp, lastUsedAt = oldTimestamp)

        // 3 repeated event items about ordering coffee
        val ev1 = MemoryItem("e1", MemoryKind.EVENT, "点了一杯生椰拿铁", createdAt = now)
        val ev2 = MemoryItem("e2", MemoryKind.EVENT, "下午点了生椰拿铁外卖", createdAt = now)
        val ev3 = MemoryItem("e3", MemoryKind.EVENT, "请同事喝生椰拿铁", createdAt = now)

        val (res, updated) = MemoryNightlyOrganizer.evaluateOrganization(listOf(coldItem, pinnedItem, ev1, ev2, ev3), now)
        assertEquals(1, res.archivedCount) // coldItem archived
        assertTrue("Pinned item must not be archived", updated.first { it.id == "p1" }.status == "active")
        assertEquals("coldItem should have archived status", "archived", updated.first { it.id == "c1" }.status)
        assertTrue("Frequent events should produce a new preference", res.newPreferences.isNotEmpty())
    }
}
