package cn.pocket.assistant.pc

import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import cn.pocket.assistant.BuildConfig
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.security.MessageDigest

class ReportSaveInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val content = ("# 电脑报告\n\n" + "测试内容 🌐\n".repeat(1500)).toByteArray()
    private val report = HostedReport("a".repeat(32), 4, content.size,
        MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) })

    @Test fun saveNeedsAnExplicitTap() {
        var clicks=0
        ui.setContent { MaterialTheme { ReportAction(report, false, "") { clicks++ } } }
        ui.onNodeWithTag("pc-report").assertIsDisplayed()
        ui.runOnIdle { assertEquals(0,clicks) }
        ui.onNodeWithTag("pc-save-report").assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(1,clicks) }
    }

    @Test fun phoneDownloadsStoreMatchesBytesAndKeepsIndependentCopies() {
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk"))
        val resolver=ui.activity.contentResolver
        val ownRows=mutableListOf<HostedReportDownload.Saved>()
        try {
            repeat(2) {
                val saved=HostedReportDownload.save(resolver,report,content)
                ownRows.add(saved)
                assertTrue(saved.name.startsWith("Pangdu-") && saved.name.endsWith(".md"))
                val read=checkNotNull(resolver.openInputStream(saved.uri)).use { it.readBytes() }
                assertArrayEquals(content,read)
            }
            assertNotEquals(ownRows[0].uri,ownRows[1].uri)
            assertNotEquals(ownRows[0].name,ownRows[1].name)
            assertThrows(IllegalArgumentException::class.java) {
                HostedReportDownload.save(resolver,report,ByteArray(content.size))
            }
        } finally {
            ownRows.forEach { resolver.delete(it.uri,null,null) }
        }
    }
}
