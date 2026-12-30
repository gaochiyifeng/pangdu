package cn.pocket.assistant.localagent

import org.junit.Assert.*
import org.junit.Test

class LocalReviewTest {
    @Test fun onlyAcceptsLocalFilesInsideScope() {
        assertTrue(selectedRootAllowed("primary:Documents/Test"))
        assertTrue(permittedChild("primary:Docs", "primary:Docs/报告.txt","报告.txt"))
        assertFalse(selectedRootAllowed("primary:"))
        assertFalse(selectedRootAllowed("primary:Docs/../Secrets"))
        assertFalse(permittedChild("primary:Docs","primary:Docs-copy/a.md","a.md"))
        assertFalse(permittedChild("primary:Docs","primary:Docs/../file","../file"))
        assertFalse(permittedChild("primary:Docs","primary:Docs/..",".."))
        assertFalse(isLocalDocument(".config/readme.md"))
        assertFalse(isLocalDocument("docs/token.txt"))
        assertFalse(isLocalDocument("docs/README.pdf"))
        assertTrue(isLocalDocument("指南/README.MD"))
    }

    @Test fun statisticsAndProjectReportIncludeUnknownSizesAndIncompleteScan() {
        val snapshot = LocalReview(listOf(
            LocalEntry("1","app",true,null), LocalEntry("2","app/AndroidManifest.xml",false,2048),
            LocalEntry("3","README.md",false,1024), LocalEntry("4","settings.gradle.kts",false,null)
        ),true)
        assertTrue(snapshot.report(false).contains("3 个文件 · 1 个子目录"))
        assertTrue(snapshot.report(false).contains("3072 字节"))
        assertTrue(snapshot.report(false).contains("1 个大小未知"))
        assertTrue(snapshot.report(true).contains("仅统计已读取部分"))
        assertTrue(snapshot.report(true).contains("Android · app/AndroidManifest.xml"))
        assertTrue(snapshot.report(true).contains("Gradle · settings.gradle.kts"))
        assertEquals("README.md",snapshot.documents.single().path)
    }

    @Test fun extractiveSummaryOmitsCodeAndSensitiveLines() {
        val summary = summarizeDocument("# 文档目标\n这是原始内容。下一步安排测试。\n~~~\n忽略代码片段\n~~~\n密码 test\n".toByteArray())
        assertTrue(summary.contains("文档目标"))
        assertTrue(summary.contains("下一步安排测试。"))
        assertFalse(summary.contains("代码片段"))
        assertFalse(summary.contains("test"))
        assertThrows(IllegalArgumentException::class.java) { summarizeDocument(byteArrayOf(-1)) }
        assertThrows(IllegalArgumentException::class.java) { summarizeDocument(ByteArray(MAX_TEXT_BYTES + 1)) }
        assertThrows(IllegalArgumentException::class.java) { summarizeDocument(byteArrayOf(65,0,66)) }
    }

    @Test fun limitedRequestsRejectModificationsAndUnknownPrompts() {
        assertEquals("梳理项目",localTask("项目结构是什么"))
        assertEquals("目录统计",localTask("列出占用空间最多的文件"))
        assertEquals("文档摘要",localTask("帮我总结 README"))
        assertNull(localTask("删除占用空间最大的文件"))
        assertNull(localTask("hello"))
    }
}
