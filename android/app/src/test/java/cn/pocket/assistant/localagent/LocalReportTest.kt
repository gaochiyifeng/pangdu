package cn.pocket.assistant.localagent

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class LocalReportTest {
    private val report = LocalReport("目录统计", "合成资料 📑 · 2 个文件")
    @Test fun writesOnlyVisibleReportAndChecksUtf8Bytes() {
        val out = ByteArrayOutputStream()
        report.saveAndCheck({ out }, { out.toByteArray().inputStream() })
        assertEquals("目录统计\n\n合成资料 📑 · 2 个文件\n", out.toByteArray().decodeToString())
    }
    @Test fun missTruncationAndOldTailCannotReportSuccess() {
        listOf(null, byteArrayOf(), report.bytes().dropLast(1).toByteArray(), report.bytes() + 10.toByte()).forEach { data ->
            assertTrue(runCatching { report.saveAndCheck({ ByteArrayOutputStream() }, { data?.inputStream() }) }.isFailure)
        }
        assertTrue(runCatching { report.saveAndCheck({ null }, { report.bytes().inputStream() }) }.isFailure)
    }
    @Test fun oversizedReportDoesNotOpenDestination() {
        var opened = false
        assertTrue(runCatching { report.copy(content = "甲".repeat(50000)).saveAndCheck(
            { opened = true; null }, { null }) }.isFailure)
        assertFalse(opened)
    }
    @Test fun rejectsCloudLinksDirectoriesAndHiddenPaths() {
        val provider = "com.android.externalstorage.documents"
        assertTrue(localReportTarget("content", provider, "primary:Download/统计.TXT"))
        assertFalse(localReportTarget("content", "example", "primary:导出.txt"))
        assertFalse(localReportTarget("file", provider, "primary:导出.txt"))
        listOf("", "primary:", "primary:../结果.txt", "primary:.隐藏/结果.txt", "primary:结果.jpg", "primary:结果\n.txt").forEach {
            assertFalse(localReportTarget("content", provider, it))
        }
    }
}
