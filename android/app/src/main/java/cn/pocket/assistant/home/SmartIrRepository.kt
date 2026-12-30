package cn.pocket.assistant.home

import android.content.Context
import android.util.AtomicFile
import cn.pocket.assistant.storage.readNBytesCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Bundled MIT-licensed presets and validated private cache remain usable without GitHub access. */
internal class SmartIrRepository(
    private val context: Context,
    private val catalog: SmartIrCatalog = SmartIrCatalog(),
    private val directory: File = File(context.filesDir, "ir-catalog")
) {
    suspend fun localIndex(kind: SmartIrKind): List<SmartIrEntry> = withContext(Dispatchers.IO) {
        val bundled = optional { parseIndex(kind, asset("${kind.directory}.json", SmartIrCatalog.MAX_INDEX_BYTES)) }.orEmpty()
        val cached = optional { parseIndex(kind, read(File(directory, "${kind.directory}.json"), SmartIrCatalog.MAX_INDEX_BYTES)) }.orEmpty()
        (bundled + cached).distinctBy { it.code }
    }

    suspend fun refreshIndex(kind: SmartIrKind): List<SmartIrEntry> {
        val entries = withTimeout(15_000) { catalog.index(kind) }
        withContext(Dispatchers.IO) {
            ensureActive()
            val json = JSONArray(entries.map { JSONObject().put("code", it.code).put("manufacturer", it.manufacturer).put("models", it.models) })
            optional { write(File(directory, "${kind.directory}.json"), json.toString(), SmartIrCatalog.MAX_INDEX_BYTES) }
        }
        return entries
    }

    suspend fun preset(entry: SmartIrEntry): SmartIrPreset {
        require(entry.code in 1..999999) { "码库编号无效。" }
        val local = withContext(Dispatchers.IO) {
            optional { SmartIrCatalog.parsePreset(entry, read(presetFile(entry), SmartIrCatalog.MAX_PRESET_BYTES)) }
                ?: optional { SmartIrCatalog.parsePreset(entry, asset("codes/${entry.kind.directory}/${entry.code}.json", SmartIrCatalog.MAX_PRESET_BYTES)) }
        }
        if (local != null) return local
        val text = withTimeout(15_000) { catalog.presetText(entry) }
        return withContext(Dispatchers.Default) {
            ensureActive()
            val parsed = SmartIrCatalog.parsePreset(entry, text)
            withContext(Dispatchers.IO) {
                ensureActive()
                optional { write(presetFile(entry), text, SmartIrCatalog.MAX_PRESET_BYTES) }
            }
            parsed
        }
    }

    private fun presetFile(entry: SmartIrEntry) = File(directory, "${entry.kind.directory}-${entry.code}.json")
    private fun asset(path: String, limit: Int) = context.assets.open("ir-catalog/$path").use {
        val bytes = it.readNBytesCompat(limit + 1)
        require(bytes.size <= limit) { "本地码库超过大小限制。" }
        bytes.toString(Charsets.UTF_8)
    }
    private fun read(file: File, limit: Int): String = AtomicFile(file).openRead().use {
        val bytes = it.readNBytesCompat(limit + 1)
        require(bytes.size <= limit) { "缓存码库超过大小限制。" }
        bytes.toString(Charsets.UTF_8)
    }
    private fun write(file: File, text: String, limit: Int) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= limit)
        check(directory.isDirectory || directory.mkdirs())
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try { output.write(bytes); atomic.finishWrite(output) }
        catch (error: Exception) { atomic.failWrite(output); throw error }
    }
    private fun parseIndex(kind: SmartIrKind, text: String): List<SmartIrEntry> {
        val array = JSONArray(text)
        require(array.length() in 1..5000)
        return (0 until array.length()).map { i ->
            val item = array.getJSONObject(i)
            val code = item.getInt("code").also { require(it in 1..999999) }
            val brand = item.getString("manufacturer").also { require(it.isNotBlank() && it.length <= 100) }
            val models = item.getString("models").also { require(it.length <= 1000) }
            SmartIrEntry(kind, code, brand, models)
        }.distinctBy { it.code }
    }
    private inline fun <T> optional(block: () -> T): T? = try { block() }
    catch (error: CancellationException) { throw error }
    catch (_: Exception) { null }
}
