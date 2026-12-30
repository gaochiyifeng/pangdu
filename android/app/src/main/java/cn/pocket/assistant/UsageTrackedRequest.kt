package cn.pocket.assistant

import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.RelayException
import cn.pocket.assistant.core.Reply
import cn.pocket.assistant.usage.UsageLedger
import cn.pocket.assistant.usage.ApiUsage
import cn.pocket.assistant.usage.PriceRequestContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Tracks each network attempt, including model tests and each tool-loop round. */
internal class UsageTrackedRequest(private val ledger: UsageLedger) {
    suspend fun complete(connection: Connection, model: String, purpose: String, conversationId: String? = null, taskId: String? = null,
        requestContext: PriceRequestContext = PriceRequestContext(), request: suspend () -> Reply): Reply {
        val ticket = ledger.begin(connection, model, purpose, conversationId, taskId, requestContext)
        val startedNanos = System.nanoTime()
        fun elapsed() = ((System.nanoTime() - startedNanos).coerceAtLeast(0) / 1_000_000)
        try {
            val reply = request()
            // Stopping the AI must not discard usage already returned by the provider.
            withContext(NonCancellable) { ledger.record(ticket, safeUsage(reply.usage, connection.apiKey), elapsedMillis = elapsed()) }
            return reply
        } catch (e: CancellationException) {
            withContext(NonCancellable) { ledger.recordUnknown(ticket, "cancelled_or_timeout", elapsed()) }
            throw e
        } catch (e: Exception) {
            withContext(NonCancellable) {
                val usage = (e as? RelayException)?.usage
                if (usage != null) ledger.record(ticket, safeUsage(usage, connection.apiKey), outcome = "response_rejected", elapsedMillis = elapsed())
                else ledger.recordUnknown(ticket, "failed_usage_unavailable", elapsed())
            }
            throw e
        }
    }

    private fun safeUsage(usage: ApiUsage, key: String): ApiUsage {
        if (key.isBlank()) return usage
        return usage.copy(responseId = usage.responseId?.replace(key, "[已隐藏]"), reportedModel = usage.reportedModel?.replace(key, "[已隐藏]"),
            evidence = usage.evidence.mapValues { (field, value) ->
                if (field == "response.service_tier" || field == "response.reasoning_effort") value.replace(key, "[已隐藏]") else value
            })
    }
}
