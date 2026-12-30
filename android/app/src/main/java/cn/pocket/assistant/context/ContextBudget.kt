package cn.pocket.assistant.context

import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.ModelInfo
import cn.pocket.assistant.core.ModelContextLimits
import cn.pocket.assistant.core.Protocol
import cn.pocket.assistant.core.ToolSpec
import cn.pocket.assistant.core.Turn
import cn.pocket.assistant.attachments.AttachmentKind
import cn.pocket.assistant.attachments.requestText
import java.security.MessageDigest

data class ContextOptions(val manualContextWindow: Int? = null, val autoSummarize: Boolean = true, val compactionPercent: Int = 82)
enum class ContextLimitSource(val label: String) { UPSTREAM("中转声明"), UPSTREAM_INPUT("按中转输入上限"), MANUAL("用户预算"), ESTIMATED("中转未声明 · 本机预算") }

data class ContextIdentity(val connectionId: String, val modelId: String, val protocol: Protocol, val sourceFingerprint: String) {
    val key: String get() = "$connectionId\u0000$modelId\u0000${protocol.name}\u0000$sourceFingerprint"
}

data class ContextBudgetPlan(
    val contextWindow: Int,
    val limitSource: ContextLimitSource,
    val outputReserve: Int,
    val systemReserve: Int,
    val toolsReserve: Int,
    val protocolReserve: Int,
    val safetyReserve: Int,
    val historyBudget: Int,
    val autoSummarize: Boolean = true,
    val identity: ContextIdentity? = null,
    val blockedReason: String? = null,
    val inputLimit: Int? = null,
    val compactionPercent: Int = 82
) {
    val fixedInputReserve: Int get() = ContextEstimate.add(systemReserve, toolsReserve, protocolReserve)
    val inputBudget: Int get() = (minOf(contextWindow.toLong() - outputReserve,
        (inputLimit ?: Int.MAX_VALUE).toLong()) - safetyReserve).coerceAtLeast(0).toInt()
    val compactionThreshold: Int get() = (historyBudget.toLong() * compactionPercent.coerceIn(0, 95) / 100).toInt()
    val targetHistorySize: Int get() = (historyBudget * minOf(.58, compactionPercent.coerceAtLeast(50) / 100.0 - .15)).toInt()
    val summaryOutputTokens: Int get() = minOf(outputReserve, (contextWindow / 16).coerceIn(64, 1024)).coerceAtLeast(1)
    fun estimatedTotalInput(turns: List<Turn>): Int = ContextEstimate.add(fixedInputReserve, ContextEstimate.turns(turns))
    fun fits(turns: List<Turn>): Boolean = blockedReason == null && ContextEstimate.turns(turns) <= historyBudget
}

/** Conservative local estimates, not provider tokenizer results or billed usage. */
object ContextEstimate {
    const val IMAGE_RESERVE = 8192
    fun text(value: String): Int = value.toByteArray(Charsets.UTF_8).size
    /** BPE-aware conservative token estimate (always <= UTF-8 bytes, avoids 3.5x inflation on CJK/JSON). */
    fun approxTokens(value: String): Int {
        if (value.isEmpty()) return 0
        var ascii = 0
        var nonAscii = 0
        var i = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            if (cp <= 0x7f) ascii++ else nonAscii++
            i += Character.charCount(cp)
        }
        val asciiTokens = (ascii * 28 + 99) / 100
        val nonAsciiTokens = (nonAscii * 115 + 99) / 100
        return add(asciiTokens, nonAsciiTokens).coerceAtLeast(1)
    }
    fun add(vararg values: Int): Int = values.sumOf { it.toLong() }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    fun turn(turn: Turn): Int {
        val calls = turn.toolCalls.fold(0) { sum, call -> add(sum, 24, approxTokens(call.id), approxTokens(call.name), approxTokens(call.arguments)) }
        // Opaque native state is deliberately counted conservatively; it is never truncated.
        val imageCount = (if (turn.imageDataUrl == null) 0 else 1) +
            (if (turn.attachmentText == null) turn.attachments.count { it.kind == AttachmentKind.IMAGE } else turn.attachmentImageDataUrls.size)
        val image = (imageCount.toLong() * IMAGE_RESERVE).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        // Unprepared references are also reserved, so a preview never understates attachment cost.
        val pendingText = if (turn.attachmentText != null) 0 else turn.attachments.fold(0) { sum, ref ->
            add(sum, 256, if (ref.kind == AttachmentKind.TEXT) (ref.sizeBytes / 2).coerceAtLeast(1) else 0)
        }
        return add(16, approxTokens(turn.role), approxTokens(turn.requestText()), pendingText, turn.native?.let(::approxTokens) ?: 0, calls,
            turn.toolCallId?.let(::approxTokens) ?: 0, image)
    }
    fun turns(turns: List<Turn>): Int = turns.fold(0) { sum, item -> add(sum, turn(item)) }
    fun tools(tools: List<ToolSpec>): Int = tools.fold(0) { sum, tool -> add(sum, 48, approxTokens(tool.name), approxTokens(tool.description), approxTokens(tool.parameters.toString())) }

    fun head(value: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        var end = 0; var size = 0
        while (end < value.length) {
            val cp = value.codePointAt(end)
            val bytes = when { cp <= 0x7f -> 1; cp <= 0x7ff -> 2; cp <= 0xffff -> 3; else -> 4 }
            if (size + bytes > maxBytes) break
            size += bytes; end += Character.charCount(cp)
        }
        return value.substring(0, end)
    }

    fun excerpt(value: String, maxBytes: Int): String {
        if (text(value) <= maxBytes) return value
        val marker = "\n[节选，原文在本机]\n"
        val allowance = maxBytes - text(marker)
        if (allowance <= 0) return head(value, maxBytes)
        val first = head(value, allowance * 2 / 3)
        val remaining = allowance - text(first)
        var start = value.length; var size = 0
        while (start > 0) {
            val cp = value.codePointBefore(start)
            val bytes = when { cp <= 0x7f -> 1; cp <= 0x7ff -> 2; cp <= 0xffff -> 3; else -> 4 }
            if (size + bytes > remaining) break
            size += bytes; start -= Character.charCount(cp)
        }
        return first + marker + value.substring(start)
    }

    fun chunks(value: String, maxBytes: Int): Sequence<String> = sequence {
        require(maxBytes >= 4)
        var start = 0
        while (start < value.length) {
            var end = start; var count = 0
            while (end < value.length) {
                val cp = value.codePointAt(end)
                val bytes = when { cp <= 0x7f -> 1; cp <= 0x7ff -> 2; cp <= 0xffff -> 3; else -> 4 }
                if (count + bytes > maxBytes) break
                count += bytes; end += Character.charCount(cp)
            }
            yield(value.substring(start, end)); start = end
        }
    }
}

object ContextBudget {
    const val DEFAULT_CONTEXT_WINDOW = 128_000
    const val MIN_MANUAL_CONTEXT = 512
    const val MAX_MANUAL_CONTEXT = 4_000_000

    /** A declared upstream ceiling caps manual settings; when upstream omits a limit, user may tune up to MAX_MANUAL_CONTEXT. */
    fun windowCeiling(limits: ModelContextLimits, outputReserve: Int): Int =
        limits.total ?: limits.input?.let { ContextEstimate.add(it, outputReserve) } ?: DEFAULT_CONTEXT_WINDOW

    fun resolve(connection: Connection, model: ModelInfo, options: ContextOptions = ContextOptions(), systemPrompt: String = "", tools: List<ToolSpec> = emptyList()): ContextBudgetPlan {
        val limits = ModelContextLimits.stored(model)
        val output = minOf(connection.maxOutputTokens.coerceAtLeast(1), limits.output ?: Int.MAX_VALUE)
        val upstreamDeclared = limits.total != null || limits.input != null
        val ceiling = windowCeiling(limits, output)
        val manual = options.manualContextWindow?.takeIf { it in MIN_MANUAL_CONTEXT..MAX_MANUAL_CONTEXT }
        val window = if (upstreamDeclared) minOf(ceiling, manual ?: ceiling) else (manual ?: ceiling)
        val source = when {
            manual != null && (!upstreamDeclared || window < ceiling) -> ContextLimitSource.MANUAL
            limits.total != null -> ContextLimitSource.UPSTREAM
            limits.input != null -> ContextLimitSource.UPSTREAM_INPUT
            else -> ContextLimitSource.ESTIMATED
        }
        val system = if (systemPrompt.isEmpty()) 0 else ContextEstimate.add(16, ContextEstimate.approxTokens(systemPrompt))
        val toolCost = ContextEstimate.tools(tools)
        // When input is independently capped, lowering an unreachable portion of the total
        // must not release safety space and accidentally increase the usable input budget.
        val usableWindow = minOf(window, limits.input?.let { ContextEstimate.add(it, output) } ?: window)
        val safety = maxOf(256, usableWindow / 10)
        val protocol = 128
        val available = (minOf(window.toLong() - output, (limits.input ?: Int.MAX_VALUE).toLong()) - system - toolCost - safety - protocol).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        val reason = when {
            output >= window -> "当前输出上限 $output 已达到或超过上下文上限 $window，请先降低输出上限或核对该模型窗口。"
            available < 256 -> "预留输出、系统提示、工具定义和余量后，剩余上下文不足。请减少工具、降低输出上限，或核对模型窗口。"
            else -> null
        }
        val rawSource = connection.baseUrl.trim().trimEnd('/') + "\u0000" + connection.apiKey + "\u0000" + connection.anthropicVersion
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(rawSource.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        return ContextBudgetPlan(window, source, output, system, toolCost, protocol, safety, available, options.autoSummarize,
            ContextIdentity(connection.id, model.id, connection.protocol, fingerprint), reason, limits.input, options.compactionPercent.coerceIn(50, 95))
    }

    /** Migration helper for old tests/callers; new requests must use resolve with real model metadata. */
    internal fun legacyHistoryBudget(budget: Int): ContextBudgetPlan = ContextBudgetPlan(
        contextWindow = budget.coerceAtLeast(1), limitSource = ContextLimitSource.ESTIMATED, outputReserve = 0,
        systemReserve = 0, toolsReserve = 0, protocolReserve = 0, safetyReserve = 0, historyBudget = budget.coerceAtLeast(1)
    )
}
