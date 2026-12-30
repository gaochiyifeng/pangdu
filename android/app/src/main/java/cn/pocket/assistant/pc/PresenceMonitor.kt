package cn.pocket.assistant.pc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.text.DateFormat
import java.util.Date

/** Recheck a row's consent and visibility once it reaches the front of the queue. */
internal class ListPresenceSlots {
    private val slots=Semaphore(2)
    suspend fun lookup(allowed:()->Boolean,query:suspend ()->Presence.Record?):Presence.Record? =
        slots.withPermit {
            currentCoroutineContext().ensureActive()
            if(allowed()) query() else null
        }
}

/** Owned by the visible page. No background polling, route changes or SSH logins. */
internal suspend fun monitorPresence(
    allowed: () -> Boolean,
    query: suspend () -> Presence.Record?,
    publish: (Presence.Record?, String) -> Unit,
    now: () -> Long = System::currentTimeMillis
) {
    while (currentCoroutineContext().isActive && allowed()) {
        val record = try {
            query()
        } catch (e: CancellationException) {
            throw e
        } catch (_: PairingRejected) {
            if (allowed()) publish(null, "请重新配对")
            return
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (!allowed()) return
            publish(null, "未能查询心跳")
            delay(30_000L)
            continue
        }
        currentCoroutineContext().ensureActive()
        if (!allowed()) return
        val time = now()
        if (record == null || !record.valid(time)) {
            publish(null, "暂无有效心跳")
            delay(30_000L)
            continue
        }
        val stamp = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(record.seen))
        publish(record, "心跳 $stamp · " + if(record.routes.isEmpty()) "无公网地址" else "未连接")
        // Never leave an expired route visible, including during a slow follow-up query.
        val remaining = (record.seen + 90_000L - time).coerceIn(1L, 90_000L)
        delay(minOf(remaining, 30_000L))
        if (!allowed()) return
        if (remaining <= 30_000L) {
            publish(null, "心跳已过期")
            delay(30_000L - remaining)
        } else if (remaining <= 38_000L) {
            publish(null, "正在更新心跳…")
        }
    }
}
