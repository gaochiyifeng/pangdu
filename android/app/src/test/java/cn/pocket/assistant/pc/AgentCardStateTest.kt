package cn.pocket.assistant.pc

import org.junit.Assert.*
import org.junit.Test

class AgentCardStateTest {
    private fun request(vararg choices: AgentChoice) = AgentPermission(8, "查看差异", choices.toList())

    @Test fun usesOnlyProtocolKindsRegardlessOfOrderOrMisleadingLabels() {
        val permission = request(
            AgentChoice("no", "允许", "reject_once"),
            AgentChoice("yes", "拒绝", "allow_once"),
            AgentChoice("persist", "允许本次", "allow_always")
        )
        assertEquals("yes", permission.uniqueChoiceId("allow_once"))
        assertEquals("no", permission.uniqueChoiceId("reject_once"))
        assertNull(permission.uniqueChoiceId("allow_always"))
        assertNull(request().uniqueChoiceId("allow_once"))
    }

    @Test fun ambiguousAndBlankOptionsCannotAuthorize() {
        val a = AgentChoice("a", "允许", "allow_once")
        assertNull(request(a, a.copy(id = "b")).uniqueChoiceId("allow_once"))
        assertNull(request(a, a.copy(kind = "reject_once")).uniqueChoiceId("allow_once"))
        assertNull(request(a.copy(id = "  ")).uniqueChoiceId("allow_once"))
        assertNull(request(a.copy(kind = "allow_always")).uniqueChoiceId("allow_once"))
    }

    @Test fun normalizesToolStatesWithoutAssumingUnknownIsSuccess() {
        val event = AgentEvent("1", "写入", "pending")
        assertEquals("等待中", event.statusLabel)
        assertEquals("执行中", event.copy(status = "in_progress").statusLabel)
        assertEquals("已完成", event.copy(status = "COMPLETED").statusLabel)
        assertEquals("失败", event.copy(status = "failed").statusLabel)
        assertEquals("状态未知", event.copy(status = "other").statusLabel)
        assertFalse(event.hasDiff)
        assertTrue(event.copy(before = "old").hasDiff)
        assertTrue(event.copy(after = "new").hasDiff)
    }

    @Test fun previewPreservesNumbersAndIndentationAndMakesControlCharactersVisible() {
        val preview = codePreview("文字 abc\r\n  23\t24\r\u202eabc\u0000")
        assertFalse(preview.truncated)
        assertEquals("  1  文字 abc\n  2    23\t24\n  3  �abc�", preview.content)
    }

    @Test fun previewBoundsLinesAndLengthAndMarksEveryTruncatedCase() {
        val lines = (1..200).joinToString("\n")
        assertFalse(codePreview(lines).truncated)
        val preview = codePreview(lines + "\n201")
        assertTrue(preview.truncated)
        assertEquals(200, preview.content.lines().size)
        assertEquals("200  200", preview.content.lines().last())
        val limit = "a".repeat(4096)
        assertFalse(codePreview(limit).truncated)
        assertTrue(codePreview(limit + "x").truncated)
        assertEquals(codePreview(limit).content, codePreview(limit + "x").content)
    }
}
