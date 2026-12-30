package cn.pocket.assistant.pc

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** The active discovery window lasts at most eight seconds and resolves a single matching instance. */
@Suppress("DEPRECATION")
private suspend fun findComputer(context: Context, pc: Computer): Computer? = withTimeoutOrNull(8_000) {
    val nsd = context.getSystemService(NsdManager::class.java) ?: return@withTimeoutOrNull null
    suspendCancellableCoroutine<Computer?> { continuation ->
        val done = AtomicBoolean()
        val resolving = AtomicBoolean()
        lateinit var discovery: NsdManager.DiscoveryListener
        lateinit var resolver: NsdManager.ResolveListener
        fun stop() {
            runCatching { nsd.stopServiceDiscovery(discovery) }
            if (Build.VERSION.SDK_INT >= 34 && resolving.get())
                runCatching { nsd.stopServiceResolution(resolver) }
        }
        fun finish(result: Computer?) {
            if (done.compareAndSet(false, true)) {
                stop()
                continuation.resume(result)
            }
        }
        resolver = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, reason: Int) {
                resolving.set(false)
                finish(null)
            }
            override fun onServiceResolved(info: NsdServiceInfo) {
                resolving.set(false)
                if (done.get()) return
                finish(runCatching {
                    val hosts = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
                    LanDiscovery.propose(pc, info.serviceType, info.serviceName, info.port, hosts)
                }.getOrNull())
            }
        }
        discovery = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) { if (done.get()) stop() }
            override fun onStartDiscoveryFailed(type: String, error: Int) = finish(null)
            override fun onStopDiscoveryFailed(type: String, error: Int) = finish(null)
            override fun onDiscoveryStopped(type: String) = finish(null)
            override fun onServiceLost(info: NsdServiceInfo) {
                if (LanDiscovery.matches(pc, info.serviceType, info.serviceName)) finish(null)
            }
            override fun onServiceFound(info: NsdServiceInfo) {
                if (done.get() || !LanDiscovery.matches(pc, info.serviceType, info.serviceName)) return
                if (!resolving.compareAndSet(false, true)) return
                if (done.get()) return
                runCatching { nsd.resolveService(info, resolver) }.onFailure { finish(null) }
            }
        }
        runCatching { nsd.discoverServices(LanDiscovery.TYPE, NsdManager.PROTOCOL_DNS_SD, discovery) }
            .onFailure { finish(null) }
        continuation.invokeOnCancellation {
            if (done.compareAndSet(false, true)) stop()
        }
    }
}

@Composable
internal fun LanDiscoveryButton(pc: Computer, save: (Computer) -> Unit) {
    if (pc.pairedPhone.isEmpty() || LanDiscovery.label(pc.fingerprint) == null) return
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var search by remember(pc) { mutableStateOf<Job?>(null) }
    var result by remember(pc) { mutableStateOf<Computer?>(null) }
    var notice by remember(pc) { mutableStateOf("") }
    DisposableEffect(owner, pc) {
        val observer = object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) {
                search?.cancel()
                search = null
                result = null
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { search?.cancel(); owner.lifecycle.removeObserver(observer) }
    }
    TextButton(onClick = {
        notice = ""
        if (search != null) {
            search?.cancel()
            search = null
        } else {
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val candidate = findComputer(context, pc)
                    ensureActive()
                    when {
                        candidate == null -> notice = "未找到这台电脑。请连接同一网络，并在电脑端打开「允许同网发现」。"
                        pc.host == candidate.host && pc.altHost == candidate.altHost -> notice = "已找到这台电脑，地址未变。"
                        else -> result = candidate
                    }
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { notice = "同网发现不可用，可重新扫码或手动编辑地址。" }
                finally { if (search === coroutineContext[Job]) search = null }
            }
            search = job
            job.start()
        }
    }, modifier = Modifier.testTag("pc-discover")) {
        Text(if (search == null) "同网查找新地址" else "正在查找 · 取消")
    }
    if (notice.isNotBlank()) Text(notice, style = MaterialTheme.typography.bodySmall)
    result?.let { next ->
        AlertDialog(onDismissRequest = { result = null }, title = { Text("更新电脑地址？") },
            text = {
                Column {
                    Text(pc.name)
                    Text("原地址 " + pc.host)
                    Text("新地址 " + next.host)
                    if (next.altHost.isNotEmpty()) Text("备用地址 " + next.altHost)
                    Text("仅更新地址。下次手动连接时仍须匹配原 SSH 指纹。")
                }
            },
            confirmButton = { TextButton({ result = null; save(next) }) { Text("更新地址") } },
            dismissButton = { TextButton({ result = null }) { Text("取消") } })
    }
}
