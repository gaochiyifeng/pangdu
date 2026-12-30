package cn.pocket.assistant.usage

import android.content.Context
import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.Protocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal fun Connection.usageRelay() = UsageRelay(platformId.take(100), id.take(180),
    baseUrl.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}:${it.port}" }.orEmpty())

data class UsageLedgerState(val loaded: Boolean = false, val entries: List<UsageEntry> = emptyList(), val prices: List<PriceRule> = emptyList(),
    val prunedRequests: Long = 0, val warning: String? = null, val storageBlocked: Boolean = false, val archives:List<UsageArchive> = emptyList(),
    val lostRecords: Long = 0, val reassessments: List<UsageReassessment> = emptyList(), val reassessmentWarning: String? = null)

/** One instance per app process. No message text, image, key or full API URL is stored here. */
class UsageLedger internal constructor(private val file: File, private val limit: Int = MAX_ENTRIES, private val defaultPricing: DefaultPricingCatalog? = null) {
    private val lock = Any()
    private val pendingLossIds = mutableSetOf<String>()
    private val reassessmentStore = ReassessmentStore(File(file.parentFile,file.nameWithoutExtension+"-reassessments-v1.json"))
    private var reassessmentsLoaded = false
    private val _state = MutableStateFlow(UsageLedgerState())
    val state: StateFlow<UsageLedgerState> = _state.asStateFlow()

    suspend fun refresh() { withContext(Dispatchers.IO) { synchronized(lock) { load(); loadReassessments() } }; reestimateHistory() }

    suspend fun prepareDefaultPrices(connection: Connection, modelIds: Set<String>, force: Boolean = false): PricingCatalog? {
        val result = defaultPricing?.prepare(connection, modelIds, force)
        reestimateHistory()
        return result
    }

    /** Supplement retained unknown records with current reference prices, never overwrite raw usage. */
    suspend fun reestimateHistory(): Int = withContext(Dispatchers.IO) {
        val provider = defaultPricing ?: return@withContext 0
        val originals = synchronized(lock) { load(); loadReassessments();
            if (_state.value.storageBlocked || _state.value.reassessmentWarning != null) emptyList() else _state.value.entries.filter { it.cost.money == null && it.usage.hasTokenUsage } }
        val additions = mutableListOf<UsageReassessment>()
        for (entry in originals) {
            val t = entry.ticket
            val connection = Connection(t.connectionId,t.platformId,t.connectionName,t.endpointOrigin,"",runCatching { Protocol.valueOf(t.protocol) }.getOrDefault(Protocol.CHAT_COMPLETIONS))
            val price = provider.cachedRule(connection,t.modelId) ?: continue
            val fingerprint = ReassessmentStore.fingerprint(entry.usage)
            val exists = synchronized(lock) { _state.value.reassessments.any { it.entryId == t.id && it.usageFingerprint == fingerprint &&
                it.calculatorVersion == ReassessmentStore.VERSION && it.price == price } }
            if (exists) continue
            val amount = UsageAccounting.cost(entry.usage,price,t.requestContext)
            if (amount.money != null) additions += UsageReassessment(t.id,System.currentTimeMillis(),ReassessmentStore.VERSION,fingerprint,
                UsageArchive.from(entry).key,price,entry.cost,amount)
        }
        synchronized(lock) {
            if (additions.isEmpty()) return@synchronized 0
            val current = _state.value.reassessments
            val fresh = additions.filter { item -> current.none { it.entryId == item.entryId && it.usageFingerprint == item.usageFingerprint && it.price == item.price && it.calculatorVersion == item.calculatorVersion } }
            try { reassessmentStore.write(current+fresh); _state.value = _state.value.copy(reassessments = current+fresh); fresh.size }
            catch (_: Exception) { _state.value = _state.value.copy(reassessmentWarning = "历史补估未保存；原始账本保持不变。"); 0 }
        }
    }

    private fun loadReassessments() {
        if (reassessmentsLoaded) return
        reassessmentsLoaded = true
        try { _state.value = _state.value.copy(reassessments = reassessmentStore.read()) }
        catch (_: Exception) { _state.value = _state.value.copy(reassessmentWarning = "历史补估记录无法读取，原文件已保留；原始账本仍可查看。") }
    }

    suspend fun begin(connection: Connection, modelId: String, purpose: String = "chat", conversationId: String? = null, taskId: String? = null,
        requestContext: PriceRequestContext = PriceRequestContext()): UsageTicket = withContext(Dispatchers.IO) {
        val defaultRule = defaultPricing?.cachedRule(connection, modelId)
        synchronized(lock) {
            load()
            val scope = PriceScope.forConnection(connection)
            val prices = _state.value.prices.filter { rule ->
                rule.connectionScope == scope || (rule.sourceKind == "manual" && rule.connectionScope == null)
            }
            val selected = prices.firstOrNull { it.connectionId == connection.id && it.modelId == modelId }
                ?: prices.firstOrNull { it.connectionId == connection.id && it.modelId == null } ?: defaultRule
            val relay = connection.usageRelay()
            fun safe(text:String)=if(connection.apiKey.isBlank())text.take(180) else text.replace(connection.apiKey,"[已隐藏]").take(180)
            UsageTicket(UUID.randomUUID().toString(),System.currentTimeMillis(),relay.platformId,relay.connectionId,
                safe(connection.name),relay.endpointOrigin,safe(modelId),
                connection.protocol.name,purpose.take(80),selected?.copy(), conversationId?.let { UsageConversation.stored(it, connection.apiKey) }, taskId?.let(::safe), requestContext,
                defaultRule?.takeUnless { it == selected }?.copy())
        }
    }

    /** Idempotent for the same request ticket. Never overwrite a response with a later unknown result. */
    suspend fun record(ticket: UsageTicket, usage: ApiUsage, outcome: String = "completed", elapsedMillis: Long? = null): Boolean = withContext(Dispatchers.IO) {
        synchronized(lock) {
            load()
            if (_state.value.storageBlocked) {
                recordLoss(ticket.id,"账本无法读取，原文件已保留，暂时不能写入新请求。"); return@synchronized false
            }
            if (_state.value.entries.any { it.ticket.id == ticket.id }) return@synchronized true
            try {
                val all = _state.value.entries + UsageEntry(ticket,usage,outcome.take(100),UsageAccounting.cost(ticket,usage), elapsedMillis?.takeIf { it >= 0 })
                val excess = (all.size - limit).coerceAtLeast(0)
                val archives=_state.value.archives.associateBy{it.key}.toMutableMap()
                all.take(excess).forEach { old ->
                    val archive=UsageArchive.from(old)
                    val previous = archives[archive.key]
                    archives[archive.key]=archive.copy(summary=UsageAccounting.combine(listOfNotNull(previous?.summary,archive.summary)),
                        elapsedTotalMillis = Math.addExact(previous?.elapsedTotalMillis ?: 0, archive.elapsedTotalMillis),
                        measuredRequests = Math.addExact(previous?.measuredRequests ?: 0, archive.measuredRequests))
                }
                val recovered=if(ticket.id in pendingLossIds)1L else 0L
                save(_state.value.copy(entries = all.takeLast(limit), archives=archives.values.toList(), prunedRequests = _state.value.prunedRequests + excess,
                    lostRecords=(_state.value.lostRecords-recovered).coerceAtLeast(0),warning = null))
                pendingLossIds.remove(ticket.id)
                true
            } catch (_: Exception) { recordLoss(ticket.id,"用量账本保存失败；聊天结果已保留。"); false }
        }
    }
    suspend fun recordUnknown(ticket: UsageTicket, reason: String, elapsedMillis: Long? = null): Boolean = record(ticket,
        ApiUsage.unknown(runCatching { Protocol.valueOf(ticket.protocol) }.getOrDefault(Protocol.CHAT_COMPLETIONS)),reason, elapsedMillis)

    suspend fun setPrice(rule: PriceRule): Boolean = withContext(Dispatchers.IO) {
        synchronized(lock) {
            load()
            if (_state.value.storageBlocked) return@synchronized false
            try {
                val prices = _state.value.prices.filterNot { it.connectionId == rule.connectionId && it.modelId == rule.modelId } + rule
                require(prices.size <= MAX_PRICES) { "价格规则过多。" }
                save(_state.value.copy(prices = prices,warning = null)); true
            } catch (_: Exception) { warn("价格未能保存，旧价格继续有效。"); false }
        }
    }
    /** Validate and merge one complete catalog snapshot, then persist once. No historical costs change. */
    suspend fun importPrices(connectionId: String, rules: List<PriceRule>, replaceManual: Boolean = false): Boolean {
        val batch = rules.toList()
        return withContext(Dispatchers.IO) {
            synchronized(lock) {
                load()
                if (_state.value.storageBlocked) return@synchronized false
                try {
                    require(connectionId.isNotBlank() && connectionId.length <= 180) { "请选择有效的 API 连接。" }
                    require(batch.isNotEmpty()) { "没有可导入的价格。" }
                    require(batch.size <= MAX_PRICES) { "本批价格超过 $MAX_PRICES 条，未导入任何价格。" }
                    require(batch.all { it.connectionId == connectionId && it.modelId != null && it.sourceKind != "manual" && it.connectionScope != null }) {
                        "导入价格必须属于所选连接，包含精确模型 ID、导入来源与连接标识。"
                    }
                    require(batch.map { it.modelId }.toSet().size == batch.size) { "本批存在重复模型 ID，未导入任何价格。" }
                    require(batch.map { it.connectionScope }.toSet().size == 1) { "本批价格的连接标识不一致，未导入任何价格。" }
                    val previous = _state.value.prices
                    val scope = batch.first().connectionScope
                    val manualModels = previous.filter { it.connectionId == connectionId && it.sourceKind == "manual" &&
                        (it.connectionScope == null || it.connectionScope == scope) }.map { it.modelId }.toSet()
                    val applicable = batch.filter { replaceManual || it.modelId !in manualModels }
                    require(applicable.isNotEmpty()) { "所有匹配模型已有手动价格，本次已保留；没有可应用的价格。" }
                    val replacing = applicable.map { it.modelId }.toSet()
                    val merged = previous.filterNot { it.connectionId == connectionId && it.modelId in replacing } + applicable
                    require(merged.size <= MAX_PRICES) { "合并后价格超过 $MAX_PRICES 条，旧价格保持不变。" }
                    require(applicable.any { rule -> previous.none { it == rule } }) { "匹配价格与现有记录相同，没有需要更新的价格。" }
                    save(_state.value.copy(prices = merged, warning = null))
                    true
                } catch (e: IllegalArgumentException) {
                    warn("价格未导入：${e.message ?: "价格格式无效。"}"); false
                } catch (_: Exception) {
                    warn("批量价格未能保存，旧价格继续有效。"); false
                }
            }
        }
    }

    suspend fun removePrice(connectionId: String, modelId: String?): Boolean = withContext(Dispatchers.IO) {
        synchronized(lock) {
            load(); if (_state.value.storageBlocked) return@synchronized false
            try { save(_state.value.copy(prices = _state.value.prices.filterNot { it.connectionId == connectionId && it.modelId == modelId },warning=null)); true }
            catch (_: Exception) { warn("价格规则未能移除。"); false }
        }
    }

    private fun load() {
        if (_state.value.loaded) return
        if (!file.exists()) { _state.value = UsageLedgerState(loaded=true); return }
        try {
            require(file.length() <= MAX_FILE_BYTES)
            val root = JSONObject(file.readText(Charsets.UTF_8))
            require(root.getInt("version") == 1)
            val entries = root.getJSONArray("entries"); require(entries.length() <= limit)
            val prices = root.getJSONArray("prices"); require(prices.length() <= MAX_PRICES)
            val values = (0 until entries.length()).map { UsageJson.readEntry(entries.getJSONObject(it)) }
            require(values.map { it.ticket.id }.toSet().size == values.size)
            val pruned = root.optLong("pruned_requests",0); require(pruned >= 0)
            val lost=root.optLong("lost_records",0);require(lost>=0)
            val archiveJson=root.optJSONArray("archives") ?: JSONArray()
            val archives=(0 until archiveJson.length()).map{UsageJson.readArchive(archiveJson.getJSONObject(it))}
            require(archives.map{it.key}.toSet().size==archives.size)
            _state.value = UsageLedgerState(true,values,(0 until prices.length()).map { UsageJson.readPrice(prices.getJSONObject(it)) },pruned,
                warning=lossWarning(lost),archives=archives,lostRecords=lost)
        } catch (_: Exception) {
            _state.value = UsageLedgerState(loaded=true,warning="用量账本无法读取，已保留原文件且暂停写入；当前统计不可用。",storageBlocked=true)
        }
    }

    private fun save(value: UsageLedgerState) {
        val body = JSONObject().put("version",1).put("pruned_requests",value.prunedRequests).put("lost_records",value.lostRecords)
            .put("entries",JSONArray(value.entries.map(UsageJson::entry))).put("prices",JSONArray(value.prices.map(UsageJson::price))).put("archives",JSONArray(value.archives.map(UsageJson::archive)))
            .toString().toByteArray(Charsets.UTF_8)
        require(body.size <= MAX_FILE_BYTES)
        val parent = file.parentFile ?: error("No ledger directory")
        require(parent.isDirectory || parent.mkdirs())
        val temporary = File(parent,file.name + ".tmp")
        FileOutputStream(temporary).use { stream -> stream.write(body); stream.fd.sync() }
        try { Files.move(temporary.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING) }
        catch (_: AtomicMoveNotSupportedException) { Files.move(temporary.toPath(),file.toPath(),StandardCopyOption.REPLACE_EXISTING) }
        _state.value = value.copy(loaded=true,warning=mergeWarning(value.warning,value.lostRecords))
    }
    private fun recordLoss(id:String,detail:String) {
        val count=_state.value.lostRecords+if(pendingLossIds.add(id))1L else 0L
        _state.value=_state.value.copy(lostRecords=count,warning=mergeWarning("$detail 如果存储持续不可写，本次缺账计数只能在当前进程内保留；下次成功保存会一并落盘。",count))
    }
    private fun lossWarning(count:Long):String?=if(count>0)"有 $count 次请求的用量未成功保存，累计统计不完整；缺失消耗不能视为零。" else null
    private fun mergeWarning(message:String?,count:Long):String?=listOfNotNull(message,lossWarning(count)).distinct().joinToString("\n").takeIf{it.isNotBlank()}
    private fun warn(text:String) { _state.value = _state.value.copy(warning=mergeWarning(text,_state.value.lostRecords)) }

    companion object {
        const val MAX_ENTRIES = 5000
        const val MAX_PRICES = 500
        private const val MAX_FILE_BYTES = 24 * 1024 * 1024
        @Volatile private var instance: UsageLedger? = null
        fun get(context: Context): UsageLedger = instance ?: synchronized(this) {
            instance ?: UsageLedger(File(context.applicationContext.noBackupFilesDir,"usage-ledger-v1.json"), defaultPricing = DefaultPricingCatalog.get(context)).also { instance=it }
        }
    }
}
