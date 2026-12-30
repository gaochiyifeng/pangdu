package cn.pocket.assistant.extensions.skills

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipInputStream
import cn.pocket.assistant.storage.readNBytesCompat

data class SkillPackage(
    val name: String,
    val description: String,
    val files: Map<String, String>,
    val enabled: Boolean = false,
    val permissions: List<String> = emptyList()
) {
    val instructions get() = files.getValue("SKILL.md")
}

/** Imports documents only. Bundled scripts are kept as text and are never executed by this loader. */
object SkillPackages {
    const val MAX_PACKAGE_BYTES = 2 * 1024 * 1024
    const val MAX_FILE_BYTES = 256 * 1024
    const val MAX_FILES = 64

    fun import(bytes: ByteArray): SkillPackage {
        require(bytes.size <= MAX_PACKAGE_BYTES) { "技能包不能超过 2 MB。" }
        val files = if (bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte()) unzip(bytes)
            else mapOf("SKILL.md" to decode(bytes))
        val candidates = files.keys.filter { it == "SKILL.md" || it.endsWith("/SKILL.md") }
        require(candidates.size == 1) { "每次导入一个技能，包内须有且只有一个 SKILL.md。" }
        val manifest = candidates.single()
        val prefix = manifest.removeSuffix("SKILL.md")
        require(files.keys.all { it.startsWith(prefix) }) { "技能的所有文件须位于 SKILL.md 所在目录内。" }
        val relative = files.mapKeys { it.key.removePrefix(prefix) }
        val metadata = frontmatter(relative.getValue("SKILL.md"))
        val name = metadata["name"].orEmpty()
        val description = metadata["description"].orEmpty()
        require(name.length in 1..64 && Regex("[a-z0-9]+(?:-[a-z0-9]+)*").matches(name)) { "name 须为 1–64 位小写英文、数字和单连字符。" }
        require(description.isNotBlank() && description.length <= 1024) { "SKILL.md 需要 1–1024 字符的 description。" }
        require(prefix.isEmpty() || prefix.trimEnd('/').substringAfterLast('/') == name) { "技能目录名须与 name 一致。" }
        val permsRaw = metadata["permissions"] ?: metadata["pangdu.permissions"]
        val permissions = permsRaw?.split(Regex("[,;\\s]+"))?.map { it.trim().trim('[', ']', '"', '\'') }?.filter { it.isNotBlank() } ?: emptyList()
        return SkillPackage(name, description, relative, permissions = permissions)
    }

    private fun unzip(bytes: ByteArray): Map<String, String> {
        val files = linkedMapOf<String, String>()
        var total = 0
        var entries = 0
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++entries <= MAX_FILES + 32) { "技能包文件过多。" }
                val path = entry.name
                require(path.length <= 240 && !path.startsWith('/') && !path.contains('\\') && !path.contains(':') &&
                    path.split('/').none { it == ".." || it == "." } && path.none { it.code < 32 }) { "技能包包含不安全路径。" }
                if (entry.isDirectory) {
                    require(zip.read() == -1) { "技能包目录条目不能携带内容。" }
                } else {
                    require(files.size < MAX_FILES && path !in files) { "技能包文件过多或有重复路径。" }
                    val content = zip.readNBytesCompat(MAX_FILE_BYTES + 1)
                    require(content.size <= MAX_FILE_BYTES) { "单个技能文件不能超过 256 KB。" }
                    total += content.size
                    require(total <= MAX_PACKAGE_BYTES) { "技能包解压内容不能超过 2 MB。" }
                    files[path] = decode(content)
                }
                zip.closeEntry()
            }
        }
        return files
    }

    private fun decode(bytes: ByteArray): String {
        require(bytes.size <= MAX_FILE_BYTES) { "单个技能文件不能超过 256 KB。" }
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
        require('\u0000' !in text) { "此版技能包仅支持 UTF-8 文本资源，不能包含二进制文件。" }
        return text
    }

    /** Deliberately supports common scalar/folded YAML fields; tags, anchors and arbitrary YAML execution do not apply. */
    internal fun frontmatter(text: String): Map<String, String> {
        val lines = text.replace("\r\n", "\n").lines()
        require(lines.firstOrNull()?.trim() == "---") { "SKILL.md 须以 YAML 元数据开始。" }
        val end = (1 until lines.size).firstOrNull { lines[it].trim() == "---" }
            ?: error("SKILL.md 缺少元数据结束标记。")
        val result = linkedMapOf<String, String>()
        var index = 1
        while (index < end) {
            val line = lines[index++]
            if (line.isBlank() || line.trimStart().startsWith('#') || line.first().isWhitespace()) continue
            val match = Regex("([a-z][a-z-]*):\\s*(.*)").matchEntire(line) ?: continue
            val key = match.groupValues[1]
            var value = match.groupValues[2].trim()
            require(key !in result) { "技能元数据有重复字段：$key" }
            if (value in setOf(">", ">-", "|", "|-")) {
                val parts = mutableListOf<String>()
                while (index < end && (lines[index].isBlank() || lines[index].first().isWhitespace())) parts.add(lines[index++].trim())
                value = parts.joinToString(if (value.startsWith('|')) "\n" else " ").trim()
            } else if (value.startsWith('"') && value.endsWith('"') || value.startsWith('\'') && value.endsWith('\'')) {
                value = value.substring(1, value.length - 1)
            } else value = value.substringBefore(" #").trim()
            result[key] = value
        }
        return result
    }
}
