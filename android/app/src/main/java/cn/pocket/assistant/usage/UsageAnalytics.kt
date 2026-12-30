package cn.pocket.assistant.usage

import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Long conversation keys often end with the original model ID. Never truncate or parse that ID as a route. */
internal object UsageConversation {
    const val PREFIX = "usage-chat-v1#"
    fun digest(id: String) = PREFIX + MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    fun stored(id: String, key: String): String? = when {
        id.isBlank() -> null
        id.length > 180 || id.startsWith(PREFIX) || '\u0000' in id || (key.isNotBlank() && key in id) -> digest(id)
        else -> id
    }
}

/** Only the request's public origin is used. The path, credentials and mutable display name are not part of the key. */
data class UsageRelay(val platformId: String, val connectionId: String, val endpointOrigin: String) : java.io.Serializable
internal val UsageTicket.relay get() = UsageRelay(platformId, connectionId, endpointOrigin)
internal val UsageArchive.relay get() = UsageRelay(platformId, connectionId, endpointOrigin)
data class UsageRelayModel(val relay: UsageRelay, val connectionName: String, val modelId: String, val summary: UsageSummary)
internal data class UsageChoices(val labels: Map<UsageRelay, String>, val models: Map<UsageRelay, Set<String>>)

/** Limit choices to the selected conversation. A renamed or deleted relay remains identifiable by its request snapshot. */
internal fun UsageLedgerState.choices(conversationId: String?, fallbackNames: Map<String, String>): UsageChoices {
    val filter = UsageFilter(conversationId = conversationId)
    val names = mutableMapOf<UsageRelay, String>()
    val models = mutableMapOf<UsageRelay, MutableSet<String>>()
    fun add(relay: UsageRelay, name: String, model: String) {
        names[relay] = name.ifBlank { fallbackNames[relay.connectionId] ?: relay.platformId }
        models.getOrPut(relay) { mutableSetOf() }.add(model)
    }
    archives.forEach { if (filter.matchesConversation(it.conversationId)) add(it.relay, it.connectionName, it.modelId) }
    entries.forEach { row ->
        val ticket = row.ticket
        if (filter.matchesConversation(ticket.conversationId)) add(ticket.relay, ticket.connectionName, ticket.modelId)
    }
    return UsageChoices(usageRelayLabels(names), models)
}

internal fun usageRelayLabels(names: Map<UsageRelay, String>): Map<UsageRelay, String> {
    val counts = names.values.groupingBy { it }.eachCount()
    val labels = names.mapValues { (relay, name) ->
        if (counts[name] == 1) name else "$name · ${relay.endpointOrigin.ifBlank { relay.platformId }}"
    }.toMutableMap()
    // Identically named accounts on the same host must remain independently selectable.
    labels.keys.groupBy { labels.getValue(it) }.filterValues { it.size > 1 }.forEach { (label, relays) ->
        relays.sortedWith(compareBy<UsageRelay> { it.platformId }.thenBy { it.connectionId }).forEachIndexed { index, relay ->
            labels[relay] = "#${index + 1} · $label"
        }
    }
    return labels
}

data class UsageFilter(val connectionId: String? = null, val modelId: String? = null,
    val startInclusive: Long? = null, val endExclusive: Long? = null, val conversationId: String? = null,
    val relay: UsageRelay? = null) {
    private val digest by lazy { conversationId?.let(UsageConversation::digest) }
    internal fun matchesConversation(stored: String?): Boolean = conversationId == null ||
        (stored != null && if (stored.startsWith(UsageConversation.PREFIX)) stored == digest else stored == conversationId)

    fun matches(ticket: UsageTicket): Boolean = (connectionId == null || ticket.connectionId == connectionId) &&
        (relay == null || ticket.relay == relay) && (modelId == null || ticket.modelId == modelId) &&
        (startInclusive == null || ticket.startedAt >= startInclusive) && (endExclusive == null || ticket.startedAt < endExclusive) &&
        matchesConversation(ticket.conversationId)
}

data class UsageDay(val date: LocalDate, val summary: UsageSummary)
data class UsageSlice(val label: String, val requests: Int)
data class UsageDashboard(val entries: List<UsageEntry>, val summary: UsageSummary, val days: List<UsageDay>,
    val models: List<UsageSlice>, val averageElapsedMillis: Long?, val measuredRequests: Int,
    val includedArchiveRequests: Int, val excludedArchiveRequests: Int, val unassignedConversationRequests: Int, val undatedTrendRequests: Int = 0,
    val relayModels: List<UsageRelayModel> = emptyList(), val currentConversationOnly: Boolean = false,
    val relayLabels: Map<UsageRelay, String> = emptyMap())

object UsageAnalytics {
    fun dashboard(state: UsageLedgerState, filter: UsageFilter = UsageFilter(), zone: ZoneId = ZoneId.systemDefault()): UsageDashboard = buildDashboard(state.withReassessments(), filter, zone)
    private fun buildDashboard(state: UsageLedgerState, filter: UsageFilter, zone: ZoneId): UsageDashboard {
        val rows = state.entries.filter { filter.matches(it.ticket) }.sortedBy { it.ticket.startedAt }
        val archives = state.archives.filter { (filter.connectionId == null || it.connectionId == filter.connectionId) &&
            (filter.relay == null || filter.relay == it.relay) && (filter.modelId == null || it.modelId == filter.modelId) }
        var excluded = 0
        val included = archives.filter { archive ->
            when {
                filter.conversationId != null && archive.conversationId == null -> { excluded += archive.summary.requests; false }
                !filter.matchesConversation(archive.conversationId) -> false
                filter.startInclusive == null && filter.endExclusive == null -> true
                else -> {
                    val bounds = archive.bounds()
                    if (bounds == null) { excluded += archive.summary.requests; false }
                    else {
                        val (start, end) = bounds
                        val minimum = filter.startInclusive ?: Long.MIN_VALUE; val maximum = filter.endExclusive ?: Long.MAX_VALUE
                        when {
                            end <= minimum || start >= maximum -> false
                            start >= minimum && end <= maximum -> true
                            else -> { excluded += archive.summary.requests; false } // Partial bucket after a timezone change: never guess.
                        }
                    }
                }
            }
        }
        val summary = UsageAccounting.combine(listOf(UsageAccounting.summarize(rows)) + included.map { it.summary })
        val dailySummaries = rows.groupBy { Instant.ofEpochMilli(it.ticket.startedAt).atZone(zone).toLocalDate() }
            .mapValues { mutableListOf(UsageAccounting.summarize(it.value)) }.toMutableMap()
        var undated = 0
        included.forEach { archive ->
            val date = archive.dateIn(zone)
            if (date == null) undated += archive.summary.requests else dailySummaries.getOrPut(date) { mutableListOf() }.add(archive.summary)
        }
        val daily = dailySummaries.toSortedMap().map { (date, summaries) -> UsageDay(date, UsageAccounting.combine(summaries)) }
        val modelCounts = rows.groupingBy { it.ticket.modelId }.eachCount().toMutableMap()
        included.forEach { modelCounts[it.modelId] = (modelCounts[it.modelId] ?: 0) + it.summary.requests }
        val slices = modelCounts.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).map { UsageSlice(it.key, it.value) }
        val shown = if (slices.size > 5) slices.take(5) + UsageSlice("其他型号", slices.drop(5).sumOf { it.requests }) else slices
        val elapsed = rows.mapNotNull { it.elapsedMillis }
        val measured = elapsed.size + included.sumOf { it.measuredRequests }
        val average = if (measured == 0) null else ((elapsed.sumOf { it.toDouble() } + included.sumOf { it.elapsedTotalMillis.toDouble() }) / measured).toLong()
        val allChats = filter.copy(conversationId = null)
        val unassigned = if (filter.conversationId == null) 0 else state.entries.count {
            it.ticket.conversationId == null && allChats.matches(it.ticket)
        }
        return UsageDashboard(rows, summary, daily, shown, average, measured,
            included.sumOf { it.summary.requests }, excluded, unassigned, undated,
            byRelayAndModel(rows, included), filter.conversationId != null)
    }

    private fun byRelayAndModel(rows: List<UsageEntry>, included: List<UsageArchive>): List<UsageRelayModel> {
        val recent = rows.groupBy { it.ticket.relay to it.ticket.modelId }
        val archived = included.groupBy { it.relay to it.modelId }
        return (recent.keys + archived.keys).map { key ->
            val entries = recent[key].orEmpty()
            val buckets = archived[key].orEmpty()
            val name = entries.lastOrNull()?.ticket?.connectionName ?: buckets.last().connectionName
            val sums = buckets.map { it.summary } + UsageAccounting.summarize(entries)
            UsageRelayModel(key.first, name, key.second, UsageAccounting.combine(sums))
        }.sortedWith(compareByDescending<UsageRelayModel> { it.summary.requests }.thenBy { it.connectionName }.thenBy { it.modelId })
    }
}
