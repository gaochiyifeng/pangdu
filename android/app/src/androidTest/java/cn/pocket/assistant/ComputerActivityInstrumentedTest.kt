package cn.pocket.assistant

import android.net.Uri
import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.pc.*
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class ComputerActivityInstrumentedTest {
    @get:Rule val ui=createAndroidComposeRule<ComputerActivity>()
    private val inst=InstrumentationRegistry.getInstrumentation()

    @Test fun windowsCodesDecodeOnAndroidWithoutOpeningAnySocket() {
        for(name in listOf("lan","ipv6","pinned","dns")){
            val file=File.createTempFile("desktop-", ".png", inst.targetContext.cacheDir)
            try{
                inst.context.assets.open("pc/$name.png").use{src->file.outputStream().use{src.copyTo(it)}}
                val pc=readPcCode(inst.targetContext, Uri.fromFile(file))
                assertEquals(pc,Computer.restore(pc.bookmark()))
                assertEquals("小王",pc.name)
                assertEquals("小王",pc.user)
                if(name=="lan"){
                    assertEquals("192.168.1.22:21118",pc.desktopAddress())
                }
                if(name=="pinned")assertEquals(50,pc.fingerprint.length)
                if(name=="ipv6")assertTrue(pc.host.contains(":"))
            }finally{file.delete()}
        }
    }
    @Test fun editAndForgetOnlyTheNewTestBookmark(){
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk"))
        val title="试用"+UUID.randomUUID().toString().take(8)
        fun tap(s:String){
            val node = ui.onNodeWithText(s)
            if (s != "保存电脑" && s != "更新这台电脑") node.performScrollTo()
            node.assertIsDisplayed().performClick()
        }
        ui.onNodeWithText("扫码添加").assertIsDisplayed()
        tap("手动添加")
        tap("保存电脑")
        ui.onNodeWithText("请输入电脑名称").assertExists()
        val fields=ui.onAllNodes(hasSetTextAction())
        fields[0].performTextReplacement(title)
        fields[1].performTextReplacement("computer.test")
        fields[3].performTextReplacement("qa")
        tap("保存电脑")
        ui.onNodeWithText("先核对电脑身份").assertExists()
        tap("AI 智能体")
        ui.onNodeWithTag("pc-agent-choice").assert(hasText("Codex CLI")).performScrollTo().performClick()
        ui.onNodeWithText("Google · Antigravity").performClick()
        ui.onNodeWithText("电脑托管 · 断线后继续").assertExists()
        ui.onNodeWithTag("pc-host-pair-first").assertDoesNotExist()
        tap("编辑电脑")
        ui.onAllNodes(hasSetTextAction())[0].performTextReplacement(title+"2")
        tap("更新这台电脑")
        // A filled input field is not proof of submission. Require a committed bookmark.
        ui.waitUntil(10_000) { ui.onAllNodesWithText("更新这台电脑").fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithText(title+"2").assertExists()
        val stored = inst.targetContext.getSharedPreferences("pc_bookmarks", android.content.Context.MODE_PRIVATE)
        val contacts = org.json.JSONArray(stored.getString("contacts", "[]")!!)
        assertTrue((0 until contacts.length()).any { Computer.restore(contacts.getJSONObject(it)).name == title + "2" })
        ui.onNodeWithContentDescription("返回").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("扫码添加").fetchSemanticsNodes().isNotEmpty() }
        ui.activityRule.scenario.recreate()
        ui.waitUntil(10_000) { ui.onAllNodesWithText(title + "2").fetchSemanticsNodes().size == 1 }
        tap(title+"2")
        tap("移除")
        ui.onNodeWithText("移除这台电脑？").assertIsDisplayed()
        ui.onNode(hasText("移除") and hasAnyAncestor(isDialog())).performClick()
        ui.onNodeWithText(title+"2").assertDoesNotExist()
        ui.onNodeWithText("我的电脑").assertIsDisplayed()
    }
    @Test fun temporaryKeystoreIdentitySignsOnlyWithSha2(){
        val id=UUID.randomUUID().toString()
        try{
            val key=PhoneKey.get(id,true)
            assertTrue(key.publicLine().startsWith("ssh-rsa "))
            assertEquals(key.publicLine(),PhoneKey.get(id).publicLine())
            assertNotNull(key.getSignature(byteArrayOf(1),"rsa-sha2-256"))
            assertNotNull(key.getSignature(byteArrayOf(2),"rsa-sha2-512"))
            assertNull(key.getSignature(byteArrayOf(3),"ssh-rsa"))
        } finally { PhoneKey.remove(id) }
        assertFalse(PhoneKey.exists(id))
    }
}
