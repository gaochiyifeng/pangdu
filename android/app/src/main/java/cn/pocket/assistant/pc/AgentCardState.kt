package cn.pocket.assistant.pc

/** Remote labels are untrusted display text. Never infer permissions from option text or order. */
internal fun AgentPermission.uniqueChoiceId(kind: String): String? {
    if (kind !in setOf("allow_once", "reject_once")) return null
    val id = choices.singleOrNull { it.kind == kind }?.id ?: return null
    return id.takeIf { it.isNotBlank() && choices.count { c -> c.id == it } == 1 }
}

internal fun agentDisplayText(source: String): String = source.map { ch ->
    if (ch in '\u202a'..'\u202e' || ch in '\u2066'..'\u2069' ||
        (ch.isISOControl() && ch != '\n' && ch != '\t')) '�' else ch
}.joinToString("")

/** Preserve order and original whitespace. Line numbers help compare wide edits on narrow screens. */
internal data class CodePreview(val content: String, val truncated: Boolean)

private const val CODE_PREVIEW_LIMIT = 4096

internal fun codePreview(source: String): CodePreview {
    val visible = source.take(CODE_PREVIEW_LIMIT).replace("\r\n", "\n").replace('\r', '\n')
    val lines = visible.lineSequence().take(201).toList()
    val rendered = lines.take(200).mapIndexed { index, line ->
        (index + 1).toString().padStart(3) + "  " + agentDisplayText(line)
    }.joinToString("\n")
    return CodePreview(rendered, source.length > CODE_PREVIEW_LIMIT || lines.size > 200)
}
