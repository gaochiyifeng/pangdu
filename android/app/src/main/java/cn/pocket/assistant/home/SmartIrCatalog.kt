package cn.pocket.assistant.home

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class SmartIrKind(val directory: String, val document: String, val label: String) {
    CLIMATE("climate", "CLIMATE.md", "空调"), MEDIA_PLAYER("media_player", "MEDIA_PLAYER.md", "电视 / 音响")
}
data class SmartIrEntry(val kind: SmartIrKind, val code: Int, val manufacturer: String, val models: String)
data class SmartIrCommand(val path: String, val label: String, val pattern: List<Int>)
data class SmartIrPreset(val entry: SmartIrEntry, val manufacturer: String, val models: List<String>, val commands: List<SmartIrCommand>, val rejected: List<String>, val temperatureUnit: String = "C")

/** Fixed public source, no account/token, no redirects, no execution or automatic code testing. */
class SmartIrCatalog(client: OkHttpClient = OkHttpClient()) {
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()

    suspend fun index(kind: SmartIrKind): List<SmartIrEntry> {
        val text = download("docs/${kind.document}", MAX_INDEX_BYTES)
        return withContext(Dispatchers.Default) { ensureActive(); parseIndex(kind, text) }
    }
    suspend fun preset(entry: SmartIrEntry): SmartIrPreset {
        val text = presetText(entry)
        return withContext(Dispatchers.Default) { ensureActive(); parsePreset(entry, text) }
    }
    internal suspend fun presetText(entry: SmartIrEntry): String {
        require(entry.code in 1..999999) { "码库编号无效。" }
        return download("codes/${entry.kind.directory}/${entry.code}.json", MAX_PRESET_BYTES)
    }
    private suspend fun download(path: String, limit: Int): String = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(Request.Builder().url(SOURCE + path).header("Accept", "text/plain, application/json").build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(IOException("在线码库暂时无法连接，可继续使用本地品牌和已缓存方案。", e))
            }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val value = response.use {
                        require(it.isSuccessful) { if (it.code in 300..399) "码库地址发生重定向，已停止下载。" else "码库读取失败（HTTP ${it.code}）。" }
                        val body = requireNotNull(it.body) { "码库返回空内容。" }
                        require(body.contentLength() <= limit && !body.source().request(limit.toLong() + 1)) { "码库文件超过下载大小限制。" }
                        body.string()
                    }
                    if (continuation.isActive) continuation.resume(value)
                } catch (e: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(IllegalArgumentException(e.message?.take(160) ?: "码库内容读取失败。"))
                }
            }
        })
    }
    companion object {
        const val SOURCE = "https://raw.githubusercontent.com/smartHomeHub/SmartIR/master/"
        const val MAX_INDEX_BYTES = 1024 * 1024
        const val MAX_PRESET_BYTES = 2 * 1024 * 1024
        const val MAX_SELECTION = 20
        private val codeLink = Regex("\\[(\\d{1,6})]\\(\\.\\./codes/(climate|media_player)/(\\d{1,6})\\.json\\)")
        private fun plain(value: String) = value.replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), " / ")
            .replace(Regex("<[^>]*>"), "").replace("&nbsp;", " ").replace("&amp;", "&").filterNot(Char::isISOControl).trim()

        fun parseIndex(kind: SmartIrKind, text: String): List<SmartIrEntry> {
            require(text.toByteArray().size <= MAX_INDEX_BYTES) { "索引过大。" }
            var brand = ""
            val entries = mutableListOf<SmartIrEntry>()
            for (line in text.lineSequence()) {
                if (line.startsWith("#### ")) brand = plain(line.removePrefix("#### ")).take(100)
                val match = codeLink.find(line) ?: continue
                if (brand.isBlank() || match.groupValues[2] != kind.directory || match.groupValues[1] != match.groupValues[3]) continue
                val columns = line.substring(match.range.last + 1).trim().trimStart('|').split('|')
                if (columns.size < 2 || !plain(columns[1]).equals("Broadlink", true)) continue
                val code = match.groupValues[3].toIntOrNull()?.takeIf { it > 0 } ?: continue
                entries += SmartIrEntry(kind, code, brand, plain(columns[0]).take(1000))
                require(entries.size <= 5000) { "索引条目过多。" }
            }
            require(entries.isNotEmpty()) { "没有读取到可转换的 Broadlink 型号码表，可能是上游目录格式已变化。" }
            return entries.distinctBy { it.code }
        }
        fun search(entries: List<SmartIrEntry>, query: String): List<SmartIrEntry> {
            val text = query.trim()
            if (text.isBlank()) return emptyList()
            val aliases = mapOf("格力" to "gree", "美的" to "midea", "海尔" to "haier", "海信" to "hisense", "奥克斯" to "aux", "松下" to "panasonic", "索尼" to "sony", "三星" to "samsung", "飞利浦" to "philips", "大金" to "daikin", "三菱" to "mitsubishi", "小米" to "xiaomi", "东芝" to "toshiba", "日立" to "hitachi")
            val tokens = text.lowercase().split(Regex("\\s+")).map { token -> aliases.entries.fold(token) { value, alias -> value.replace(alias.key, alias.value) } }
            return entries.filter { item -> val haystack = "${item.manufacturer} ${item.models} ${item.code}".lowercase(); tokens.all { it in haystack } }
        }
        fun parsePreset(entry: SmartIrEntry, text: String): SmartIrPreset {
            require(text.toByteArray().size <= MAX_PRESET_BYTES) { "型号文件过大。" }
            val root = JSONObject(text)
            require(root.optString("supportedController").equals("Broadlink", true) && root.optString("commandsEncoding").equals("Base64", true)) { "本版仅转换 Broadlink Base64 红外码；不猜测其他编码。" }
            val brand = plain(root.getString("manufacturer")).take(100)
            val rawModels = root.getJSONArray("supportedModels")
            require(rawModels.length() in 1..500) { "支持型号信息无效。" }
            val models = (0 until rawModels.length()).map { plain(rawModels.getString(it)).take(150) }
            val commands = mutableListOf<SmartIrCommand>(); val rejected = mutableListOf<String>()
            var count = 0
            fun visit(value: Any, path: List<String>) {
                require(path.size <= 5 && count <= 6000) { "命令结构过深或条目过多。" }
                if (value is JSONObject) {
                    value.keys().asSequence().toList().sorted().forEach { key ->
                        require(key.length in 1..100 && key.none(Char::isISOControl)) { "命令名称无效。" }
                        visit(value.get(key), path + key)
                    }
                    return
                }
                count++
                require(count <= 6000) { "命令条目过多。" }
                val id = path.joinToString("/") { it.replace("~", "~0").replace("/", "~1") }
                val label = commandLabel(path)
                if (value !is String) { rejected += "$label：复合序列或未知格式，未导入"; return }
                try { commands += SmartIrCommand(id, label, BroadlinkIrDecoder.decode(value)) }
                catch (e: IllegalArgumentException) { rejected += "$label：${e.message}" }
            }
            visit(root.getJSONObject("commands"), emptyList())
            require(commands.isNotEmpty()) { "该文件没有可转换的单条红外命令。" }
            val unit = root.optString("temperatureUnit", "C").removePrefix("°").uppercase().also { require(it in setOf("C", "F")) { "不支持的温度单位。" } }
            return SmartIrPreset(entry, brand, models, commands, rejected, unit)
        }
        private fun commandLabel(path: List<String>): String {
            val translated = mapOf("off" to "关闭", "on" to "开启", "cool" to "制冷", "heat" to "制热", "dry" to "除湿", "fan_only" to "送风", "auto" to "自动", "low" to "低风", "mid" to "中风", "medium" to "中风", "high" to "高风", "mute" to "静音", "volumeDown" to "音量减", "volumeUp" to "音量加", "previousChannel" to "上一频道", "nextChannel" to "下一频道", "sources" to "信号源")
            return path.joinToString(" · ") { translated[it] ?: it }.take(180)
        }
        /** Builds raw schema only. The caller must import it; this never authorizes or transmits. */
        fun profile(preset: SmartIrPreset, chosen: Set<String>, alias: String, carrierHz: Int): IrProfile {
            require(chosen.size in 1..MAX_SELECTION) { "每次请选择 1 到 $MAX_SELECTION 条命令。" }
            require(alias.trim().length in 1..40 && alias.none(Char::isISOControl)) { "请填写 1 到 40 字的家电名称。" }
            require(carrierHz in 10000..100000) { "载波频率应为 10000 到 100000 Hz；需匹配家电。" }
            val all = preset.commands.associateBy { it.path }
            require(chosen.all { it in all }) { "选择了当前码表中不存在的命令。" }
            val commands = preset.commands.filter { it.path in chosen }.map { item ->
                val hash = MessageDigest.getInstance("SHA-256").digest((alias.trim() + "\u0000" + item.path).toByteArray()).take(8).joinToString("") { "%02x".format(it) }
                IrCommand("sir_${preset.entry.kind.directory}_${preset.entry.code}_$hash", "${alias.trim()} · ${item.label}".take(80), carrierHz, item.pattern)
            }
            return IrProfileParser.parse(IrProfile(alias.trim(), commands).json().toString())
        }
    }
}

/** Packet interpretation checked against python-broadlink remote.data_to_pulses (32.84 µs/tick).
 * Deliberately stricter than its parser: only 0x26 IR, no repeat field, exact length and zero padding.
 * A 00 0D 05 sequence inside the declared payload is a real 3333-tick gap and is preserved.
 */
object BroadlinkIrDecoder {
    fun decode(encoded: String): List<Int> {
        require(encoded.length in 8..24000 && encoded.matches(Regex("[A-Za-z0-9+/]+={0,2}"))) { "不是有效的标准 Base64。" }
        val bytes = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { throw IllegalArgumentException("Base64 数据损坏。") }
        require(bytes.size in 6..16384) { "红外包长度无效。" }
        fun byte(i: Int) = bytes[i].toInt() and 255
        require(byte(0) == 0x26) { "不是支持的红外包（不支持 RF）。" }
        require(byte(1) == 0) { "不支持带重复字段的红外包。" }
        val end = 4 + byte(2) + 256 * byte(3)
        require(end in 6..bytes.size) { "红外包声明长度与内容不符。" }
        require(bytes.size - end <= 16 && (end until bytes.size).all { byte(it) == 0 }) { "红外包含未知尾部数据。" }
        val pulses = mutableListOf<Int>()
        var index = 4; var total = 0L
        while (index < end) {
            var ticks = byte(index++)
            if (ticks == 0) {
                require(index + 1 < end) { "扩展脉冲数据被截断。" }
                ticks = 256 * byte(index) + byte(index + 1); index += 2
            }
            val micros = (ticks * 32.84).toInt()
            require(micros in 1..1_000_000) { "红外脉冲时长无效。" }
            total += micros
            require(total < 2_000_000 && pulses.size < 4096) { "单条命令超过手机时序限制。" }
            pulses += micros
        }
        require(pulses.size >= 2) { "红外时序不完整。" }
        return pulses
    }
}
