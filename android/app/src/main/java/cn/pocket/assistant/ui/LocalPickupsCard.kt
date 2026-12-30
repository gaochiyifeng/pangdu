package cn.pocket.assistant.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import cn.pocket.assistant.parcels.Parcel
import cn.pocket.assistant.parcels.ParcelCollector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
internal fun LocalPickupsCard() {
    val collector = ParcelCollector.get(LocalContext.current)
    PickupPanel(collector::current, collector::markPicked)
}

@Composable
internal fun PickupPanel(read: () -> List<Parcel>, mark: (Parcel) -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var open by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<Parcel?>(null) }
    var rows by remember { mutableStateOf<List<Parcel>?>(null) }
    var error by remember { mutableStateOf(false) }
    fun hide() {
        open = false
        pending = null
        rows = null
        error = false
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) hide()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    if (open) {
        LaunchedEffect(Unit) { delay(60_000L); hide() }
        LaunchedEffect(pending) {
            val item = pending
            if (item == null && rows != null) return@LaunchedEffect
            try {
                val next = withContext(Dispatchers.IO) {
                    if (item != null) mark(item)
                    read()
                }
                if (open && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    rows = next
                    error = item != null && next.any { it.code == item.code && it.createdAt == item.createdAt }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = true
            } finally {
                if (pending == item && item != null) pending = null
            }
        }
    }
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = .38f)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("待取快递", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                TextButton(onClick = { if (open) hide() else open = true }) {
                    Text(if (open) "收起" else "查看本机取件码")
                }
            }
            if (!open) Text("仅在本机查看，离开页面后隐藏", style = MaterialTheme.typography.bodySmall)
            else {
                if (error) Text("未能更新，请收起后重试", color = MaterialTheme.colorScheme.error)
                if (rows == null && !error) Text("正在读取…")
                if (rows?.isEmpty() == true) Text("当前没有待取件")
                rows.orEmpty().forEach { item ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(item.code, style = MaterialTheme.typography.titleMedium)
                            val label = listOf(item.station, item.carrier).filter(String::isNotBlank).joinToString(" · ")
                            if (label.isNotEmpty()) Text(label, style = MaterialTheme.typography.bodySmall)
                        }
                        OutlinedButton(enabled = pending == null, onClick = { pending = item }) { Text("已取") }
                    }
                }
            }
        }
    }
}
