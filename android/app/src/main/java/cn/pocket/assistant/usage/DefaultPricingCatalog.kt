package cn.pocket.assistant.usage

import android.content.Context
import cn.pocket.assistant.core.Connection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.math.BigDecimal
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal data class ReferencePriceSnapshot(val text: String, val fetchedAt: Long, val sourceUpdatedAt: Long?)
data class DefaultPricingState(val fetchedAt: Long? = null, val fetching: Boolean = false, val warning: String? = null, val bundled: Boolean = false)

/** Shared public directory cache. Never sends credentials or changes saved merchant/manual overrides. */
class DefaultPricingCatalog internal constructor(
    private val file: File,
    client: PricingCatalogClient? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    createClient: () -> PricingCatalogClient = { PricingCatalogClient() },
    private val bundledSnapshot: (() -> ReferencePriceSnapshot?)? = null
) {
    // Reading the bundled or cached price list must not initialize OkHttp/TLS on first composition.
    private val remoteClient by lazy { client ?: createClient() }
    private val lock = Mutex()
    @Volatile private var loaded = false
    @Volatile private var snapshot: ReferencePriceSnapshot? = null
    @Volatile private var bundled: ReferencePriceSnapshot? = null
    private val ruleCache = object : LinkedHashMap<String, Pair<ReferencePriceSnapshot, PriceRule?>>(64, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<ReferencePriceSnapshot, PriceRule?>>?) = size > 512
    }
    private var attemptedAt: Long? = null
    private val _state = MutableStateFlow(DefaultPricingState())
    val state = _state.asStateFlow()

    suspend fun prepare(connection: Connection, modelIds: Set<String>, force: Boolean = false): PricingCatalog? = withContext(Dispatchers.IO) {
        lock.withLock {
            load()
            if (modelIds.isEmpty()) return@withLock null
            val now = clock()
            val fresh = !_state.value.bundled && snapshot?.let { now >= it.fetchedAt && now - it.fetchedAt < CACHE_AGE_MS } == true
            val retryAllowed = attemptedAt?.let { now < it || now - it >= RETRY_DELAY_MS } != false
            if (force || (!fresh && retryAllowed)) {
                attemptedAt = now
                _state.value = _state.value.copy(fetching = true, warning = null)
                try {
                    val fetched = remoteClient.fetchReferenceSnapshot()
                    // Validate before replacing either the in-memory or on-disk last good snapshot.
                    parse(fetched, connection, modelIds)
                    save(fetched)
                    snapshot = fetched
                    _state.value = DefaultPricingState(fetched.fetchedAt)
                } catch (e: CancellationException) { _state.value = _state.value.copy(fetching = false); throw e }
                catch (_: Exception) {
                    _state.value = _state.value.copy(fetching = false, warning = if (snapshot != null)
                        "默认价格目录更新失败，继续使用已缓存的目录；下载时间可在价格详情查看。"
                    else "默认价格目录暂不可用，未获取价格的请求保留费用未知。")
                }
            }
            mergedCatalog(connection, modelIds)
        }
    }

    /** Network-free request snapshot lookup; warm the public cache separately at app/model-list load. */
    suspend fun cachedRule(connection: Connection, modelId: String): PriceRule? = withContext(Dispatchers.IO) {
        load()
        val current = snapshot ?: return@withContext null
        val key = PriceScope.forConnection(connection) + "\u0000" + modelId
        synchronized(ruleCache) { ruleCache[key]?.takeIf { it.first === current } }?.let { return@withContext it.second }
        val rule = mergedCatalog(connection, setOf(modelId))?.groups?.singleOrNull()?.rules?.singleOrNull()
        synchronized(ruleCache) { ruleCache[key] = current to rule }
        rule
    }
    suspend fun cachedCatalog(connection: Connection, modelIds: Set<String>): PricingCatalog? = withContext(Dispatchers.IO) {
        load(); mergedCatalog(connection, modelIds)
    }

    /** A partial/older remote catalog must not hide a newer APK model or an estimable price. */
    private fun mergedCatalog(connection: Connection, modelIds: Set<String>): PricingCatalog? {
        val sources = listOfNotNull(snapshot, bundled).distinct().sortedByDescending { it.sourceUpdatedAt ?: it.fetchedAt }
        val parsed = sources.mapNotNull { source -> runCatching { source to parse(source, connection, modelIds) }.getOrNull() }
        if (parsed.isEmpty()) return null
        val rules = linkedMapOf<String, PriceRule>()
        parsed.forEach { (source, catalog) -> catalog.groups.flatMap { it.rules }.forEach row@ { rule ->
            val id = rule.modelId ?: return@row
            if (rules[id] == null || rules[id]?.estimationUnavailableReason != null && rule.estimationUnavailableReason == null) {
                rules[id] = if (source === bundled && snapshot !== bundled) rule.copy(sourceLabel = "sub2api 内置目录参考价（逐型号回退）") else rule
            }
        } }
        return parsed.first().second.copy(groups = if (rules.isEmpty()) emptyList() else listOf(PricingGroup("catalog", "自动参考价格", rules.values.toList())),
            notes = parsed.flatMap { it.second.notes }.distinct() + "缓存与内置目录按逐型号匹配；缺项或旧目录不遮住可用内置价。")
    }

    private fun parse(value: ReferencePriceSnapshot, connection: Connection, modelIds: Set<String>): PricingCatalog {
        if (modelIds.size > 500) {
            val pages = modelIds.toList().chunked(500).map { parse(value, connection, it.toSet()) }
            val rules = pages.flatMap { it.groups }.flatMap { it.rules }
            return pages.first().copy(groups = if (rules.isEmpty()) emptyList() else listOf(PricingGroup("catalog", "目录参考价", rules)), skipped = 0)
        }
        val parsed = PricingCatalogParser.parse(value.text, connection, modelIds, "sub2api 默认价格目录", value.fetchedAt)
        require(parsed.groups.all { it.id == "catalog" }) { "默认目录格式无效" }
        return parsed.copy(groups = parsed.groups.map { group -> group.copy(rules = group.rules.map { rule ->
            rule.copy(sourceKind = "sub2api_default", sourceLabel = "sub2api 默认目录参考价", sourceUpdatedAt = value.sourceUpdatedAt,
                sourceUrl = PricingCatalogClient.REFERENCE_URL, appliedMultiplier = BigDecimal.ONE, multiplierBasis = "目录基础价 × 1；未取得商家分组或个人倍率")
        }) }, notes = parsed.notes + "默认自动采用精确型号的目录基础价，不要求逐模型填写；手动与商家价格优先。")
    }

    @Synchronized private fun load() {
        if (loaded) return
        loaded = true
        bundled = runCatching { bundledSnapshot?.invoke() }.getOrNull()
        snapshot = bundled
        if (snapshot != null) _state.value = DefaultPricingState(snapshot!!.fetchedAt, bundled = true)
        if (!file.isFile) return
        try {
            require(file.length() <= PricingCatalogParser.MAX_BYTES * 2L)
            val root = JSONObject(file.readText())
            require(root.getInt("version") == 1 && root.getString("source") == PricingCatalogClient.REFERENCE_URL)
            val text = root.getString("catalog")
            require(text.toByteArray(Charsets.UTF_8).size <= PricingCatalogParser.MAX_BYTES)
            val fetched = root.getLong("fetched_at"); require(fetched in 1..253402300799999L)
            val modified = if (root.isNull("source_updated_at")) null else root.getLong("source_updated_at").also { require(it in 0..253402300799999L) }
            snapshot = ReferencePriceSnapshot(text, fetched, modified)
            _state.value = DefaultPricingState(fetched)
        } catch (_: Exception) { _state.value = _state.value.copy(warning = if (snapshot != null) "缓存无法读取，已使用内置参考价。" else "默认目录缓存无法读取，将在联网时重新获取。") }
    }

    private fun save(value: ReferencePriceSnapshot) {
        val bytes = JSONObject().put("version", 1).put("source", PricingCatalogClient.REFERENCE_URL).put("catalog", value.text)
            .put("fetched_at", value.fetchedAt).put("source_updated_at", value.sourceUpdatedAt ?: JSONObject.NULL).toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= PricingCatalogParser.MAX_BYTES * 2)
        val parent = requireNotNull(file.parentFile); require(parent.isDirectory || parent.mkdirs())
        val temp = File(parent, file.name + ".tmp")
        FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
        try { Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
        catch (_: AtomicMoveNotSupportedException) { Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING) }
    }

    companion object {
        const val CACHE_AGE_MS = 24 * 60 * 60 * 1000L
        private const val RETRY_DELAY_MS = 15 * 60 * 1000L
        @Volatile private var instance: DefaultPricingCatalog? = null
        fun get(context: Context): DefaultPricingCatalog = instance ?: synchronized(this) {
            instance ?: DefaultPricingCatalog(File(context.applicationContext.noBackupFilesDir, "sub2api-price-directory-v1.json"), bundledSnapshot = {
                val text = context.applicationContext.assets.open("pricing/sub2api-reference-20261107.json").bufferedReader().use { it.readText() }
                require(text.toByteArray(Charsets.UTF_8).size <= PricingCatalogParser.MAX_BYTES)
                ReferencePriceSnapshot(text, 1794009600000L, null)
            }).also { instance = it }
        }
    }
}
