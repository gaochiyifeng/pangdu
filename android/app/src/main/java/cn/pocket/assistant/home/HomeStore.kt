package cn.pocket.assistant.home

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import cn.pocket.assistant.storage.readNBytesCompat
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class HomeStored(
    val connection: HomeConnection? = null,
    val allowedEntities: Set<String> = emptySet(),
    val irProfile: IrProfile? = null,
    val allowedIr: Set<String> = emptySet(),
    val pairedIrDevices: List<IrPairedDevice> = emptyList(),
    val remoteDevices: List<IrRemoteDevice> = emptyList(),
    val scenes: List<HomeScene> = emptyList(),
    val sceneRuns: List<HomeSceneRun> = emptyList()
)

/** Pure payload codec. The encrypted envelope and Keystore alias stay compatible with v0.004. */
internal object HomeStoreJson {
    fun encode(value: HomeStored): JSONObject {
        val profile = value.irProfile?.let { IrProfileParser.parse(it.json().toString()) }
        val records = IrPairingRecords.validateAll(value.pairedIrDevices, profile)
        require(value.allowedIr.all { id -> profile?.commands?.any { it.id == id } == true }) { "授权引用了不存在的红外命令。" }
        val obj = JSONObject().put("version", 2)
            .put("remote_devices", JSONArray(value.remoteDevices.map { IrRemoteDevice.parse(it.json()).json() }))
            .put("scenes", JSONArray(value.scenes.map { HomeScene.parse(it.json()).json() }))
            .put("scene_runs", JSONArray(value.sceneRuns.map { HomeSceneRun.parse(it.json()).json() }))
            .put("allowed_entities", JSONArray(value.allowedEntities.toList())).put("allowed_ir", JSONArray(value.allowedIr.toList()))
            .put("paired_ir_devices", JSONArray(records.map { record ->
                JSONObject().put("id", record.id).put("name", record.name).put("kind", record.kind)
                    .put("brand", record.brand).put("code", record.code).put("command_ids", JSONArray(record.commandIds.toList()))
                    .put("confirmed_at", record.confirmedAt)
            }))
        value.connection?.let { obj.put("connection", JSONObject().put("url", it.url).put("token", it.token)) }
        profile?.let { obj.put("ir_profile", it.json()) }
        return obj
    }

    fun decode(obj: JSONObject): HomeStored {
        val version = if (obj.has("version")) exactLong(obj.get("version")) else 1L
        require(version in 1L..2L) { "家电配置版本不受支持。" }
        val connection = obj.optJSONObject("connection")?.let { HomePolicy.connection(it.getString("url"), it.getString("token")) }
        val profile = obj.optJSONObject("ir_profile")?.let { IrProfileParser.parse(it.toString()) }
        val array = if (obj.has("paired_ir_devices")) obj.getJSONArray("paired_ir_devices") else JSONArray()
        require(array.length() <= 100) { "已配对设备过多。" }
        val records = (0 until array.length()).map { index ->
            val record = array.getJSONObject(index)
            val code = exactLong(record.get("code"))
            require(code in 1L..999_999L) { "码库来源编号不正确。" }
            val rawIds = record.getJSONArray("command_ids")
            val ids = strings(rawIds)
            require(ids.size == rawIds.length()) { "配对记录中的命令标识重复。" }
            IrPairedDevice(record.getString("id"), record.getString("name"), record.getString("kind"), record.getString("brand"),
                code.toInt(), ids, exactLong(record.get("confirmed_at")))
        }
        val remoteArray = obj.optJSONArray("remote_devices") ?: JSONArray()
        require(remoteArray.length() <= 100) { "遥控器数量超过限制。" }
        val remotes = (0 until remoteArray.length()).map { IrRemoteDevice.parse(remoteArray.getJSONObject(it)) }
        require(remotes.map { it.id }.distinct().size == remotes.size) { "遥控器标识重复。" }
        val scenesArray = obj.optJSONArray("scenes") ?: JSONArray()
        val runsArray = obj.optJSONArray("scene_runs") ?: JSONArray()
        require(scenesArray.length() <= 30 && runsArray.length() <= 40) { "场景或计划数量过多。" }
        val scenes = (0 until scenesArray.length()).map { HomeScene.parse(scenesArray.getJSONObject(it)) }
        val runs = (0 until runsArray.length()).map { HomeSceneRun.parse(runsArray.getJSONObject(it)) }
        require(scenes.map { it.id }.distinct().size == scenes.size && runs.map { it.id }.distinct().size == runs.size)
        return HomeStored(connection, strings(obj.optJSONArray("allowed_entities")).filter(HomePolicy::validEntityId).toSet(), profile,
            strings(obj.optJSONArray("allowed_ir")).intersect(profile?.commands?.map { it.id }?.toSet().orEmpty()),
            IrPairingRecords.validateAll(records, profile), remotes, scenes, runs)
    }

    private fun exactLong(value: Any): Long {
        require(value is Int || value is Long) { "家电配置中的编号和确认时间必须为整数。" }
        return (value as Number).toLong()
    }
    private fun strings(array: JSONArray?): Set<String> = array?.let { (0 until it.length()).map { index -> it.getString(index) }.toSet() }.orEmpty()
}

/** Separate credential scope, excluded from backups. Loading failures never silently replace the saved data. */
internal class HomeStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "home-control.bin"))
    private val alias = "pandu-home-control-v1"
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    @Synchronized fun load(): HomeStored {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return HomeStored()
        val bytes = file.openRead().use { it.readNBytesCompat(400_001) }
        require(bytes.size in 30..400_000 && bytes[0] == 1.toByte()) { "家电配置加密数据不正确。" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
        val obj = JSONObject(String(cipher.doFinal(bytes.copyOfRange(13, bytes.size)), Charsets.UTF_8))
        return HomeStoreJson.decode(obj)
    }
    @Synchronized fun save(value: HomeStored) {
        val obj = HomeStoreJson.encode(value)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = byteArrayOf(1) + cipher.iv + cipher.doFinal(obj.toString().toByteArray(Charsets.UTF_8))
        require(bytes.size <= 400_000) { "家电配置过大，请减少授权设备或缩小红外码表。" }
        val stream = file.startWrite()
        try { stream.write(bytes); file.finishWrite(stream) } catch (e: Exception) { file.failWrite(stream); throw e }
    }
    @Synchronized fun clear() { file.delete() }
}
