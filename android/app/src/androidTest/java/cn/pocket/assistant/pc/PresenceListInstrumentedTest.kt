package cn.pocket.assistant.pc

import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.remember
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import cn.pocket.assistant.BuildConfig
import cn.pocket.assistant.ui.PocketTheme
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

/** Simulated directory only. No real pairing, requests, discovery or login. */
class PresenceListInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private fun paired(name: String) = Computer(name = name, user = "qa", host = "local.test",
        fingerprint = Computer.fingerprint(UUID.randomUUID().toString().toByteArray()),
        pairedPhone = "a".repeat(64), lastConnected = 1000L)

    @Test fun separateListConsentAndExplicitAddressReviewNeverLogIn() {
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk"))
        val vm = ui.runOnIdle { ViewModelProvider(ui.activity)[ComputerSession::class.java] }
        val first = paired("甲")
        val second = paired("乙")
        val service = "https://directory.test"
        val calls = mutableListOf<String>()
        try {
            ui.runOnIdle {
                vm.remember(first)
                vm.directory(first, service)
                vm.setListRefreshEnabled(first, true)
                check(!vm.refreshEnabled(first))
                check(!vm.listRefreshEnabled(first, "https://other.test"))
                vm.remember(second)
                vm.directory(second, service)
                vm.setRefreshEnabled(second, true)
                check(!vm.listRefreshEnabled(second))
                vm.select(null)
            }
            ui.setContent {
                PocketTheme {
                    val slots = remember { ListPresenceSlots() }
                    if (vm.selected == null) Column {
                        for (device in listOf(first, second)) {
                            SavedPresence(device, vm, slots) { pc, base ->
                                check(base == service)
                                calls.add(pc.id)
                                Presence.Record(System.currentTimeMillis(), listOf("2606:4700:4700::1111"), pc)
                            }
                        }
                    }
                }
            }
            val action = hasTestTag("pc-list-review-" + first.id)
            ui.waitUntil(5000) { ui.onAllNodes(action).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("pc-list-heartbeat-" + second.id).assertDoesNotExist()
            ui.onNode(action).performClick()
            ui.onNodeWithText("取消").performClick()
            ui.runOnIdle {
                check(calls.isNotEmpty() && calls.all { it == first.id })
                check(vm.selected == null && first in vm.computers && !vm.connected && !vm.starting)
            }
            ui.onNode(action).performClick()
            ui.onNodeWithText("更新地址").performClick()
            ui.runOnIdle {
                val updated = requireNotNull(vm.selected)
                check(updated.id == first.id && updated.host == "2606:4700:4700::1111")
                check(updated.lastConnected == first.lastConnected && second in vm.computers)
                check(!vm.connected && !vm.starting)
                check(vm.listRefreshEnabled(updated))
                vm.directory(updated, "https://other.test")
                vm.directory(updated, service)
                check(!vm.listRefreshEnabled(updated))
            }
        } finally {
            ui.runOnIdle {
                vm.computers.filter { it.id == first.id || it.id == second.id }.forEach(vm::forget)
            }
        }
    }
}
