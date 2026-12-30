package cn.pocket.assistant.home

import android.content.Context
import android.util.AtomicFile
import cn.pocket.assistant.storage.readNBytesCompat
import java.io.File

/** Content-addressed snapshots: catalog refresh cannot silently change paired signals. */
internal class IrRemoteStore(context: Context) {
    private val root = File(context.noBackupFilesDir, "ir-remotes")
    @Synchronized fun save(profile: IrRemoteProfile): String {
        val text = profile.json().toString()
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= IrRemoteProfile.MAX_BYTES) { "完整遥控方案超过容量限制。" }
        val hash = IrRemoteProfile.hash(text)
        check(root.isDirectory || root.mkdirs()) { "不能创建遥控码库目录。" }
        val file = file(hash)
        if (file.baseFile.exists()) { load(hash); return hash }
        require((root.listFiles()?.sumOf { it.length() } ?: 0L) + bytes.size <= 128L * 1024 * 1024) { "遥控码库达到128MB容量上限，请先移除不用的遥控器。" }
        val out = file.startWrite()
        try { out.write(bytes); file.finishWrite(out) } catch (e: Exception) { file.failWrite(out); throw e }
        return hash
    }
    @Synchronized fun load(hash: String): IrRemoteProfile {
        val text = file(hash).openRead().use { input -> val bytes = input.readNBytesCompat(IrRemoteProfile.MAX_BYTES + 1)
            require(bytes.size <= IrRemoteProfile.MAX_BYTES); bytes.toString(Charsets.UTF_8) }
        require(IrRemoteProfile.hash(text) == hash) { "遥控器码库校验失败，未发送任何信号。" }
        return IrRemoteProfile.parse(text)
    }
    @Synchronized fun prune(retained: Set<String>) {
        root.listFiles()?.filter { it.name.matches(Regex("[a-f0-9]{64}\\.json")) && it.name.removeSuffix(".json") !in retained }
            ?.forEach { AtomicFile(it).delete() }
    }
    private fun file(hash: String): AtomicFile {
        require(hash.matches(Regex("[a-f0-9]{64}")))
        return AtomicFile(File(root, "$hash.json"))
    }
}
