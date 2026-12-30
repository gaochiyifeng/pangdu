package cn.pocket.assistant

import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import cn.pocket.assistant.pc.ComputerSession
import cn.pocket.assistant.pc.Computer
import cn.pocket.assistant.pc.DeviceCode
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

/** No camera launch, device discovery, credentials or network. Stop before connecting. */
class NativeDesktopNavigationInstrumentedTest {
    @get:Rule val ui=createAndroidComposeRule<ComputerActivity>()
    private fun tap(text:String)=ui.onNodeWithText(text).performScrollTo().performClick()
    private fun back()=ui.onNodeWithContentDescription("返回").performClick()
    private fun desktop()=ui.onNodeWithTag("desktop-open").performScrollTo().performClick()

    @Test fun pairingGuideReturnsToTheOriginalPickerWithoutOpeningACameraOrSession(){
        val vm=ui.runOnIdle { ViewModelProvider(ui.activity)[ComputerSession::class.java] }
        val original=ui.runOnIdle { vm.computers.toList() }
        for(inDesktop in listOf(false,true)){
            if(inDesktop) desktop()
            ui.onNodeWithTag("pc-setup-check").assert(hasText("连接检查",substring=true))
            ui.onNodeWithTag("pc-setup-bookmark").assert(hasText("只存书签",substring=true))
            for(tag in listOf("pc-scan","pc-gallery","pc-manual","pc-pair")){
                ui.onNodeWithTag(tag).assertHasClickAction()
            }
            ui.onNodeWithTag("desktop-code").assertExists()
            ui.onNodeWithTag("pc-pair").performScrollTo().performClick()
            ui.onNodeWithTag("pc-pair-guide").assertExists()
            ui.onNodeWithTag("pc-pair-scan").assertHasClickAction()
            ui.onNodeWithTag("pc-pair-gallery").assertHasClickAction()
            ui.onNodeWithText("查看和控制分开授权",substring=true).assertExists()
            ui.onNodeWithTag("desktop-code").assertDoesNotExist()
            ui.onNodeWithText("连接指南").performClick()
            ui.onNodeWithText("首次连接").assertExists()
            back()
            ui.onNodeWithTag("pc-pair-guide").assertExists()
            back()
            ui.onNodeWithText(if(inDesktop)"选择要查看的电脑" else "我的电脑").assertExists()
            ui.onNodeWithTag("pc-setup").assertExists()
            ui.runOnIdle { check(vm.selected==null && !vm.starting && !vm.connected && vm.computers==original) }
        }
    }

    @Test fun sessionCodeDoesNotTriggerDiscoveryOrBookmarkSelection(){
        ui.onNodeWithTag("desktop-code").performScrollTo().performTextReplacement("123456")
        ui.onNodeWithTag("pc-code-hint").assert(hasText("六位码",substring=true))
        ui.onNodeWithTag("desktop-code-search").assertDoesNotExist()
        ui.onNodeWithTag("desktop-code-saved").assertDoesNotExist()
        val vm=ui.runOnIdle { ViewModelProvider(ui.activity)[ComputerSession::class.java] }
        ui.runOnIdle { check(vm.selected==null && !vm.starting && !vm.connected) }
    }

    @Test fun onlyPairedBookmarksCanOpenOrRememberAService(){
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk"))
        val vm=ui.runOnIdle { ViewModelProvider(ui.activity)[ComputerSession::class.java] }
        val pc=Computer(name="测试用户",host="device.test",user="qa",
            fingerprint=Computer.fingerprint(UUID.randomUUID().toString().toByteArray()))
        val paired=pc.copy(pairedPhone="f".repeat(64))
        try {
            ui.runOnIdle { vm.remember(pc) }
            ui.onNodeWithTag("pc-presence").assertDoesNotExist()
            ui.onNodeWithTag("pc-bookmark-status").assertExists()
            ui.onNodeWithTag("pc-paired-tools").assertDoesNotExist()
            ui.runOnIdle { vm.remember(paired) }
            ui.onNodeWithTag("pc-bookmark-status").assertDoesNotExist()
            ui.onNodeWithTag("pc-paired-tools").assertExists()
            tap("跨网找回")
            ui.onNodeWithText("查询心跳").performClick()
            ui.onNodeWithText("请填写 HTTPS 服务地址，不含路径、账号和参数").assertExists()
            ui.onNodeWithText("取消").performClick()
            ui.runOnIdle { vm.directory(paired,"https://example.test") }
            desktop()
            tap("跨网找回")
            ui.onNodeWithTag("pc-presence-refresh").assertIsOff().performScrollTo().performClick()
            ui.onNodeWithTag("pc-presence-refresh").assertIsOn()
            ui.runOnIdle { check(vm.refreshEnabled(paired) && !vm.listRefreshEnabled(paired)) }
            ui.onNodeWithTag("pc-presence-list-refresh").assertIsOff().performScrollTo().performClick()
            ui.onNodeWithTag("pc-presence-list-refresh").assertIsOn()
            ui.runOnIdle { check(vm.listRefreshEnabled(paired)) }
            ui.onNodeWithText("清除服务地址").performScrollTo().performClick()
            ui.onNodeWithText("已清除本机服务地址").assertExists()
            ui.runOnIdle { check(!vm.refreshEnabled(paired) && !vm.listRefreshEnabled(paired)) }
            ui.runOnIdle { check(vm.directory(paired).isEmpty() && !vm.connected && !vm.starting) }
        } finally { ui.runOnIdle { vm.forget(paired) } }
    }

    @Test fun codesOnlyOfferDiscoveryAndSavedMatchesNeverStartLogin(){
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk"))
        val vm=ui.runOnIdle { ViewModelProvider(ui.activity)[ComputerSession::class.java] }
        val pc=Computer(name="设备码测试",host="device.test",user="qa",
            fingerprint=Computer.fingerprint(UUID.randomUUID().toString().toByteArray()))
        val code=DeviceCode.format(checkNotNull(DeviceCode.of(pc)))
        try{
            desktop()
            ui.onNodeWithTag("desktop-code").performTextReplacement(code)
            ui.onNodeWithTag("desktop-code-search").assertHasClickAction()
            ui.onNodeWithTag("pc-code-prepare").assert(hasText("允许同网发现",substring=true))
            ui.runOnIdle { vm.remember(pc); vm.select(null) }
            ui.onNodeWithTag("desktop-code").performTextReplacement(code)
            ui.onNodeWithTag("desktop-code-search").assertDoesNotExist()
            ui.onNodeWithTag("pc-code-prepare").assertDoesNotExist()
            ui.onNodeWithTag("desktop-code-saved").performScrollTo().performClick()
            ui.onNodeWithText("设备码 "+code).assertExists()
            ui.onNodeWithTag("desktop-connect").assertIsNotEnabled()
            ui.runOnIdle { check(!vm.starting && !vm.connected) }
        } finally {
            ui.runOnIdle { vm.computers.singleOrNull{it.id==pc.id}?.let(vm::forget) }
        }
    }

    @Test fun desktopPickerHasAddOptionsAndBackUnwindsOneLevel(){
        desktop()
        ui.onNodeWithText("选择要查看的电脑").assertExists()
        ui.onNodeWithText("扫码添加").assertHasClickAction()
        ui.onNodeWithText("相册识别").assertHasClickAction()
        tap("手动添加")
        ui.onNodeWithText("确认电脑信息").assertExists()
        ui.onNodeWithTag("pc-bookmark-notice").assert(hasText("保存为书签",substring=true))
        ui.onNodeWithTag("pc-editor-missing").assert(hasText("主机名",substring=true))
        ui.onAllNodes(hasSetTextAction()).assertCountEquals(5)
        back()
        ui.onNodeWithText("选择要查看的电脑").assertExists()
        back()
        ui.onNodeWithText("我的电脑").assertExists()
        ui.onNodeWithTag("desktop-open").assertExists()
    }

    @Test fun manualAndSavedDevicesOpenOnlyDesktopAndLeaveTerminalIntact(){
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk"))
        val title="桌面测试-"+UUID.randomUUID().toString().take(8)
        val vm=ui.runOnIdle { ViewModelProvider(ui.activity)[ComputerSession::class.java] }
        try {
            desktop()
            tap("手动添加")
            val fields=ui.onAllNodes(hasSetTextAction())
            fields[0].performTextReplacement(title)
            fields[1].performTextReplacement("desktop.test")
            fields[3].performTextReplacement("qa")
            ui.onNodeWithText("保存电脑").assertIsDisplayed().performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithText("保存电脑").fetchSemanticsNodes().isEmpty() }
            ui.onNodeWithTag("desktop-login").assertExists()
            ui.onNodeWithTag("pc-bookmark-status").assertExists()
            ui.onNodeWithTag("pc-paired-tools").assertDoesNotExist()
            ui.onNodeWithText("先核对电脑身份").assertExists()
            ui.onNodeWithText("SSH 终端").assertDoesNotExist()
            ui.onNodeWithText("AI 智能体").assertDoesNotExist()
            back()
            tap(title)
            ui.onNodeWithTag("desktop-connect").assertIsEnabled()
            back()
            back()
            tap(title)
            ui.onNodeWithText("SSH 终端").assertExists()
            ui.onNodeWithText("AI 智能体").assertExists()
            desktop()
            ui.onNodeWithTag("desktop-login").assertExists()
            back()
            ui.onNodeWithText("AI 智能体").assertExists()
        } finally {
            ui.runOnIdle {
                vm.computers.singleOrNull { it.name==title && it.host=="desktop.test" }?.let(vm::forget)
            }
        }
    }
}
