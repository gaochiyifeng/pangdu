package cn.pocket.assistant.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryHeuristicsTest {

    @Test
    fun extractsNameAndPreference() {
        val items = MemoryHeuristics.extract("我叫小林，我喜欢喝生椰拿铁")
        assertEquals(2, items.size)
        assertTrue(items.any { it.kind == MemoryKind.PROFILE && it.content.contains("小林") })
        assertTrue(items.any { it.kind == MemoryKind.PREFERENCE && it.content.contains("生椰拿铁") })
    }

    @Test
    fun extractsDislikeWithNegation() {
        val items = MemoryHeuristics.extract("我不喜欢吵闹的地方")
        assertEquals(1, items.size)
        assertTrue(items.single().content.contains("不喜欢"))
    }

    @Test
    fun extractsExplicitRememberRule() {
        val items = MemoryHeuristics.extract("记住：以后回答先给结论")
        assertTrue(items.any { it.kind == MemoryKind.RULE })
        assertTrue(items.any { it.content.contains("先给结论") })
    }

    @Test
    fun extractsLocationFact() {
        val items = MemoryHeuristics.extract("我住在杭州，在这边工作三年了")
        assertTrue(items.any { it.kind == MemoryKind.FACT && it.content.contains("杭州") })
    }

    @Test
    fun ignoresSensitiveAndCasualText() {
        assertTrue(MemoryHeuristics.extract("我的手机号是 13800138000").isEmpty())
        assertTrue(MemoryHeuristics.extract("我的身份证 110101199003071234").isEmpty())
        assertTrue(MemoryHeuristics.extract("今天天气不错").isEmpty())
        assertTrue(MemoryHeuristics.extract("").isEmpty())
    }

    @Test
    fun ignoresIdentityNegation() {
        assertTrue(MemoryHeuristics.extract("我不是学生").none { it.content.contains("用户是学生") })
    }
}
