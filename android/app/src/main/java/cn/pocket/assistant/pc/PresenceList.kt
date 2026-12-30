package cn.pocket.assistant.pc

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Each visible card owns its result. Never promote a heartbeat to a connection. */
@Composable
internal fun SavedPresence(
    pc: Computer,
    vm: ComputerSession,
    slots: ListPresenceSlots,
    lookup: suspend (Computer, String) -> Presence.Record? = { target, base ->
        withContext(Dispatchers.IO) { Presence.query(target, base, PairingKey.get(target.id, false)) }
    }
) {
    val origin = vm.directory(pc)
    if (!vm.listRefreshEnabled(pc, origin)) return
    val owner = LocalLifecycleOwner.current
    var visible by remember { mutableStateOf(false) }
    var pulse by remember(pc, origin) { mutableStateOf<Presence.Record?>(null) }
    var status by remember(pc, origin) { mutableStateOf("") }
    var review by remember(pc, origin) { mutableStateOf<Computer?>(null) }
    val request by rememberUpdatedState(lookup)
    fun allowed() = visible && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        vm.selected == null && !vm.starting && !vm.connected && vm.listRefreshEnabled(pc, origin)
    fun proposal() = pulse?.propose(pc, System.currentTimeMillis())?.takeIf {
        it.host != pc.host || it.altHost != pc.altHost
    }

    LaunchedEffect(owner, pc, origin, visible) {
        if (!visible) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                status = "正在查心跳…"
                monitorPresence(
                    allowed = ::allowed,
                    query = { slots.lookup(::allowed) { request(pc, origin) } },
                    publish = { record, message ->
                        pulse = record
                        status = message
                        if (review != proposal()) review = null
                    }
                )
                // A rejected pairing ends refresh. Keep its explanation until the card leaves view.
                if (allowed()) awaitCancellation()
            } finally {
                pulse = null
                review = null
                status = ""
            }
        }
    }
    // The two-slot queue may add waiting time to the HTTP timeout.
    LaunchedEffect(pulse) {
        val active = pulse ?: return@LaunchedEffect
        delay((active.seen + 90_000L - System.currentTimeMillis()).coerceIn(1L, 120_000L))
        if (pulse === active) {
            pulse = null
            review = null
            status = "心跳已过期"
        }
    }
    Text(status.ifEmpty { "列表心跳已开启" }, style = MaterialTheme.typography.labelSmall,
        modifier = Modifier.testTag("pc-list-heartbeat-" + pc.id).onGloballyPositioned {
            visible = !it.boundsInWindow().isEmpty
        })
    if (proposal() != null) {
        TextButton({ if (allowed()) review = proposal() },
            modifier = Modifier.testTag("pc-list-review-" + pc.id),
            contentPadding = PaddingValues(horizontal = 4.dp)) {
            Text("核对新地址")
        }
    }
    val next = review ?: return
    AlertDialog(onDismissRequest = { review = null }, title = { Text("确认更新 · " + pc.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("原地址 " + pc.host)
                Text("优先地址 " + next.host)
                if (next.altHost.isNotBlank()) Text("备用地址 " + next.altHost)
                Text("只更新这台电脑的地址。连接时仍需手动登录并核对身份。")
            }
        }, confirmButton = {
            TextButton({
                if (allowed() && proposal() == next) {
                    vm.remember(next)
                    vm.status = "地址已更新，请确认后连接"
                }
                review = null
            }) { Text("更新地址") }
        }, dismissButton = {
            TextButton({ review = null }) { Text("取消") }
        })
}
