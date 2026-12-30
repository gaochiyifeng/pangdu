package cn.pocket.assistant.usage

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.math.BigDecimal
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Append-only calculation revisions. Original request usage/cost and request-time price never change. */
data class UsageReassessment(val entryId: String, val calculatedAt: Long, val calculatorVersion: String,
    val usageFingerprint: String, val archiveKey: String, val price: PriceRule, val originalCost: CostAssessment,
    val assessment: CostAssessment) {
    init {
        require(entryId.isNotBlank() && entryId.length <= 180 && calculatedAt > 0)
        require(usageFingerprint.matches(Regex("[a-f0-9]{64}")))
        require(originalCost.money == null && assessment.money != null && assessment.kind == "estimated")
    }
}

internal class ReassessmentStore(private val file: File) {
    fun read(): List<UsageReassessment> {
        if (!file.exists()) return emptyList()
        require(file.length() <= MAX_BYTES)
        val root = JSONObject(file.readText(Charsets.UTF_8)); require(root.getInt("version") == 1)
        val rows = root.getJSONArray("revisions"); require(rows.length() <= MAX_RECORDS)
        return (0 until rows.length()).map { i -> rows.getJSONObject(i).let { row ->
            UsageReassessment(row.getString("entry_id"),row.getLong("calculated_at"),row.getString("calculator_version"),
                row.getString("usage_fingerprint"),row.getString("archive_key"),UsageJson.readPrice(row.getJSONObject("price")),
                UsageJson.readCost(row.getJSONObject("original_cost")),UsageJson.readCost(row.getJSONObject("assessment")))
        } }
    }
    fun write(records: List<UsageReassessment>) {
        require(records.size <= MAX_RECORDS) { "补估审计记录已满，原记录保留。" }
        val bytes = JSONObject().put("version",1).put("revisions",JSONArray(records.map { r -> JSONObject()
            .put("entry_id",r.entryId).put("calculated_at",r.calculatedAt).put("calculator_version",r.calculatorVersion)
            .put("usage_fingerprint",r.usageFingerprint).put("archive_key",r.archiveKey).put("price",UsageJson.price(r.price))
            .put("original_cost",UsageJson.cost(r.originalCost)).put("assessment",UsageJson.cost(r.assessment))
        })).toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_BYTES)
        val parent = requireNotNull(file.parentFile); require(parent.isDirectory || parent.mkdirs())
        val temp = File(parent,file.name+".tmp")
        FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
        try { Files.move(temp.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING) }
        catch (_: AtomicMoveNotSupportedException) { Files.move(temp.toPath(),file.toPath(),StandardCopyOption.REPLACE_EXISTING) }
    }
    companion object {
        const val VERSION = "pangdu-pricing-v10-1"
        const val MAX_RECORDS = 20_000
        private const val MAX_BYTES = 48 * 1024 * 1024
        fun fingerprint(usage: ApiUsage): String = MessageDigest.getInstance("SHA-256")
            .digest(canonical(UsageJson.usage(usage)).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
        private fun canonical(value: Any?): String = when(value) {
            null, JSONObject.NULL -> "null"
            is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",","{","}") { JSONObject.quote(it)+":"+canonical(value.get(it)) }
            is JSONArray -> (0 until value.length()).joinToString(",","[","]") { canonical(value.get(it)) }
            is String -> JSONObject.quote(value)
            else -> value.toString()
        }
    }
}

/** A view projection only. Serialization and future accounting always receive the original state. */
fun UsageLedgerState.withReassessments(): UsageLedgerState {
    if (reassessments.isEmpty()) return this
    val latest = reassessments.groupBy { it.entryId }.mapValues { (_, versions) -> versions.maxBy { it.calculatedAt } }
    val liveIds = entries.map { it.ticket.id }.toSet()
    val displayEntries = entries.map { entry ->
        val revision = latest[entry.ticket.id]
        if (revision != null && entry.cost.money == null && revision.usageFingerprint == ReassessmentStore.fingerprint(entry.usage))
            entry.copy(cost = revision.assessment.copy(note = "历史补估 · ${revision.calculatorVersion} · ${revision.calculatedAt}；原始用量与费用记录保留。${revision.assessment.note}")) else entry
    }
    val archived = latest.values.filter { it.entryId !in liveIds }.groupBy { it.archiveKey }
    val displayArchives = archives.map { archive ->
        var summary = archive.summary
        archived[archive.key].orEmpty().forEach { revision ->
            // Only original unknown costs can be supplemented; request/token counters are unchanged.
            if (summary.unknownCostRequests > 0) {
                val money = requireNotNull(revision.assessment.money)
                val old = summary.costs[money.currency] ?: CurrencySummary(BigDecimal.ZERO,BigDecimal.ZERO,0,0)
                summary = summary.copy(costs = summary.costs + (money.currency to old.copy(estimated = old.estimated.add(money.amount), estimatedRequests = old.estimatedRequests+1)),
                    unknownCostRequests = summary.unknownCostRequests-1, partialCostRequests = summary.partialCostRequests + if(revision.assessment.partial)1 else 0)
            }
        }
        archive.copy(summary = summary)
    }
    return copy(entries = displayEntries, archives = displayArchives, reassessments = emptyList())
}
