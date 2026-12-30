package cn.pocket.assistant.pc

import org.junit.Assert.*
import org.junit.Test

class UploadDraftTest {
    private val pc = Computer(name="测试电脑", host="192.168.2.15", user="alice",
        fingerprint="SHA256:"+"B".repeat(43), pairedPhone="a".repeat(64)).checked()

    @Test fun onlyThePairedOwnerCanReuseAnUpload() {
        val draft = requireNotNull(UploadDraft.create(pc,"日志.txt","只在内存"))
        assertTrue(draft.forComputer(pc.copy(host="192.168.2.18", lastConnected=2000)))
        for (other in listOf(null,pc.copy(id="other"),pc.copy(user="other"),pc.copy(port=2200),
            pc.copy(pairedPhone="b".repeat(64)),pc.copy(fingerprint="SHA256:"+"A".repeat(43))))
            assertFalse(draft.forComputer(other))
        assertFalse(draft.toString().contains(draft.text))
        assertNull(UploadDraft.create(pc.copy(pairedPhone=""), "报告.md", "未配对"))
    }

    @Test fun requestLimitIncludesTheFullMaterialAndHeaders() {
        val draft = requireNotNull(UploadDraft.create(pc, "input.txt", "x".repeat(12000)))
        val prompt = requireNotNull(draft.prompt("评".repeat(draft.available)))
        assertEquals(16000, prompt.length)
        assertTrue(prompt.endsWith(draft.text))
        assertTrue(prompt.contains(draft.name))
        assertNull(draft.prompt(" "))
        assertNull(draft.prompt("z".repeat(draft.available + 1)))
    }

    @Test fun unsafeOrOversizedContentIsNeverStaged() {
        for (name in listOf("../日志.txt", "任务.exe", ".txt", "a\u202E.txt"))
            assertNull(UploadDraft.create(pc,name,"hello"))
        for (text in listOf("", "\n", "a\u0000", "a".repeat(12001), "中".repeat(11000)))
            assertNull(UploadDraft.create(pc,"log.txt",text))
    }
}
