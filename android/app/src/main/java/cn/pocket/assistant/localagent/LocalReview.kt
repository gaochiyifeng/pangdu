package cn.pocket.assistant.localagent

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Locale

internal data class LocalEntry(val id: String, val path: String, val directory: Boolean, val bytes: Long?)
internal data class LocalReview(val entries: List<LocalEntry>, val partial: Boolean) {
    val files = entries.filterNot { it.directory }
    val documents = files.filter { isLocalDocument(it.path) }.sortedBy { it.path.lowercase() }
    private fun String.suffix() = substringAfterLast('/', this).substringAfterLast('.', "").lowercase().ifBlank { "无扩展名" }
    private fun String.baseName() = substringAfterLast('/').lowercase()

    fun report(project: Boolean): String = buildString {
        if (partial) appendLine("仅统计已读取部分，目录过深、项目过多或有不可访问内容。")
        val unknown = files.count { it.bytes == null }
        val total = files.sumOf { (it.bytes ?: 0).toBigInteger() }
        appendLine("${files.size} 个文件 · ${entries.size-files.size} 个子目录")
        appendLine("已知大小 $total 字节" + if (unknown > 0) "，另有 $unknown 个大小未知" else "")
        if (project) {
            val markers = mapOf("settings.gradle.kts" to "Gradle", "settings.gradle" to "Gradle",
                "build.gradle.kts" to "Gradle", "build.gradle" to "Gradle",
                "androidmanifest.xml" to "Android", "package.json" to "JavaScript / TypeScript",
                "cargo.toml" to "Rust", "pyproject.toml" to "Python", "requirements.txt" to "Python",
                "go.mod" to "Go", "pom.xml" to "Maven", "oh-package.json5" to "HarmonyOS")
            val detected = files.mapNotNull { row -> markers[row.path.baseName()]?.let { "$it · ${row.path}" } }
            appendLine()
            appendLine("项目线索")
            if (detected.isEmpty()) appendLine("未发现常见项目配置文件。")
            detected.take(10).forEach { appendLine(it) }
            val guides = documents.filter { it.path.baseName().startsWith("readme") }
            if (guides.isNotEmpty()) {
                appendLine()
                appendLine("建议先读")
                guides.take(5).forEach { appendLine(it.path) }
            }
            val top = entries.filter { it.directory && '/' !in it.path }.take(12)
            if (top.isNotEmpty()) {
                appendLine()
                appendLine("一级目录")
                top.forEach { appendLine(it.path) }
            }
        } else {
            if (files.isNotEmpty()) {
                appendLine()
                appendLine("常见类型")
                files.groupingBy { it.path.suffix() }.eachCount().entries.sortedByDescending { it.value }
                    .take(8).forEach { appendLine("${it.key} · ${it.value} 个") }
            }
            val largest = files.filter { it.bytes != null }.sortedByDescending { it.bytes }.take(5)
            if (largest.isNotEmpty()) {
                appendLine()
                appendLine("占用较大的文件")
                largest.forEach { appendLine("${it.path} · ${it.bytes} 字节") }
            }
        }
    }.trim()
}

internal const val MAX_TEXT_BYTES = 128 * 1024
internal fun localTask(prompt: String): String? {
    val text = prompt.trim().lowercase(Locale.ROOT)
    return when {
        text.isEmpty() || listOf("删除", "写入", "改名", "移动", "执行", "上传", "安装", "修改", "运行").any { it in text } -> null
        listOf("文档", "摘要", "要点", "摘录", "总结", "readme").any { it in text } -> "文档摘要"
        listOf("梳理", "项目", "结构", "框架").any { it in text } -> "梳理项目"
        listOf("目录", "文件", "统计", "占用", "大小", "空间").any { it in text } -> "目录统计"
        else -> null
    }
}
private val hiddenOrSensitive = Regex("(?i)(?:password|credential|secret|private[-_ ]?key|token|api[-_ ]?key|密钥|口令|密码|凭据)")
internal fun isLocalDocument(path: String) = path.split('/').all {
    it.isNotBlank() && !it.startsWith('.') && !hiddenOrSensitive.containsMatchIn(it)
} && path.substringAfterLast('.', "").lowercase() in setOf("md", "txt", "markdown", "rst")

internal fun permittedChild(parent: String, child: String, name: String): Boolean =
    name.length in 1..255 && name != "." && name != ".." && name.none { it.isISOControl() || it == '/' || it == '\\' || it in '\u202a'..'\u202e' } &&
        child == parent.trimEnd('/') + "/" + name

internal fun selectedRootAllowed(id: String): Boolean {
    val path = id.substringAfter(':', "")
    return id.length in 3..1024 && id.substringBefore(':').matches(Regex("[A-Za-z0-9_-]+")) &&
        path.split('/').all { part -> part.isNotBlank() && !part.startsWith('.') && part.none { it.isISOControl() || it == '\\' } }
}

internal fun summarizeDocument(data: ByteArray): String {
    require(data.size <= MAX_TEXT_BYTES) { "文档超过 128 KiB，请选择更小的文件。" }
    val content = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString().removePrefix("\uFEFF")
    } catch (_: CharacterCodingException) {
        throw IllegalArgumentException("请选择 UTF-8 编码的纯文本。")
    }
    require(content.none { it.isISOControl() && it !in "\r\n\t" }) { "文件含二进制内容，已停止读取。" }
    val headings = linkedSetOf<String>()
    val sentences = linkedSetOf<String>()
    var inFence = false
    val blocked = Regex("(?i)(?:bearer\\s+|sk-[a-zA-Z0-9_-]{8,}|begin [a-z ]*private key|[a-zA-Z0-9+/=_-]{40,})")
    val boundary = Regex("(?<=[。！？!?])|(?<=\\.)\\s+")
    content.lineSequence().forEach { row ->
        val line = row.trim()
        if (line.startsWith("```") || line.startsWith("~~~")) { inFence = !inFence; return@forEach }
        if (inFence || line.isBlank() || hiddenOrSensitive.containsMatchIn(line) || blocked.containsMatchIn(line)) return@forEach
        if (line.startsWith('#')) {
            if (headings.size < 6) line.trimStart('#', ' ').takeIf { it.isNotBlank() }?.let { headings += it.take(80) }
        } else if (sentences.size < 100) {
            boundary.split(line, 8).map { it.trim().trimStart('-', '*', ' ') }.filter { it.length >= 5 }
                .forEach { sentences += it.take(180) }
        }
    }
    if (headings.isEmpty() && sentences.isEmpty()) return "没有找到可摘录的正文。"
    val keywords = listOf("目标", "结论", "重要", "注意", "步骤", "建议", "下一步", "summary", "important", "todo")
    val selected = sentences.withIndex().sortedByDescending { sentence ->
        keywords.count { sentence.value.lowercase(Locale.ROOT).contains(it) } * 10 + if (sentence.index == 0) 2 else 0
    }.take(5).sortedBy { it.index }
    return buildString {
        if (headings.isNotEmpty()) appendLine("章节 · " + headings.joinToString(" / "))
        if (selected.isNotEmpty()) {
            appendLine("原文要点")
            selected.forEach { appendLine("• " + it.value) }
        }
    }.trim()
}
