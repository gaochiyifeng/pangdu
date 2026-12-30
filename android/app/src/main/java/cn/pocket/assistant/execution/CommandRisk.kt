package cn.pocket.assistant.execution

import java.nio.charset.StandardCharsets

/**
 * Terminal command safety risk classification and output bounding (T30-01, T30-04).
 * Pure Kotlin logic for robust JVM unit testing.
 */
enum class RiskLevel {
    ALLOW,   // Safe read-only or harmless inspection command
    CONFIRM, // Potentially disruptive command requiring explicit confirmation
    REJECT   // Dangerous / destructive command unconditionally blocked
}

data class CommandEvaluation(
    val level: RiskLevel,
    val reason: String,
    val matchedRule: String? = null
)

object CommandRisk {

    // Destructive commands that are never permitted
    private val REJECT_PATTERNS = listOf(
        Regex("""(?i)\brm\s+.*-(?:[a-z]*r|[a-z]*R).*/\s*$""") to "禁止递归删除根目录",
        Regex("""(?i)\brm\s+.*-(?:[a-z]*r|[a-z]*R).*/\*""") to "禁止递归通配删除根目录下所有内容",
        Regex("""(?i)\brm\s+.*-(?:[a-z]*r|[a-z]*R).*/(?:system|data|boot|recovery|vendor|odm|apex)""") to "禁止删除系统关键系统目录",
        Regex("""(?i)\bmkfs(?:\.[a-z0-9]+)?\b""") to "禁止格式化文件系统",
        Regex("""(?i)\bdd\s+.*of=/dev/(?:block|sd|hd|nvme|mmcblk)""") to "禁止向块设备直接裸写",
        Regex("""(?i):\(\)\s*\{\s*:\|:&\s*\};:""") to "禁止执行 Fork 炸弹",
        Regex("""(?i)>\s*/dev/(?:urandom|sda|kmem|mem|block)""") to "禁止重定向覆盖关键设备文件",
        Regex("""(?i)\bchmod\s+-[a-z]*R[a-z]*\s+777\s+/""") to "禁止将系统根目录递归设为全局可写",
        Regex("""(?i)\breboot\s+(?:bootloader|recovery|edl|fastboot)\b""") to "禁止进入刷机/恢复引导模式",
        Regex("""(?i)\bfastboot\b""") to "禁止执行 fastboot 底层刷机指令"
    )

    // Commands that alter state, kill processes, or make network writes requiring user confirmation
    private val CONFIRM_PATTERNS = listOf(
        Regex("""(?i)\brm\b""") to "包含文件删除操作",
        Regex("""(?i)\b(?:pkill|killall)\b""") to "包含批量终止进程操作",
        Regex("""(?i)\bkill\s+-[0-9a-z]+\b""") to "包含信号终止进程操作",
        Regex("""(?i)\breboot\b""") to "包含重启设备操作",
        Regex("""(?i)\bpm\s+(?:uninstall|clear|disable)\b""") to "包含卸载或停用应用数据操作",
        Regex("""(?i)\bsettings\s+put\b""") to "包含修改系统底层偏好设置操作",
        Regex("""(?i)\b(?:iptables|ip6tables)\b""") to "包含修改系统防火墙规则操作",
        Regex("""(?i)\bgit\s+reset\s+--hard\b""") to "包含强行重置覆盖代码仓库操作",
        Regex("""(?i)\bgit\s+push\s+.*--force\b""") to "包含强行覆盖远程 Git 分支操作",
        Regex("""(?i)\b(?:chmod|chown)\b""") to "包含变更文件权限或所有者操作",
        Regex("""(?i)\bmv\b""") to "包含移动或重命名文件操作"
    )

    /**
     * Evaluates a shell command string against safety rules.
     */
    fun evaluate(command: String): CommandEvaluation {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) {
            return CommandEvaluation(RiskLevel.ALLOW, "空命令")
        }

        // 1. Check REJECT patterns first
        for ((pattern, reason) in REJECT_PATTERNS) {
            if (pattern.containsMatchIn(trimmed)) {
                return CommandEvaluation(RiskLevel.REJECT, "危险命令拦截: $reason", pattern.pattern)
            }
        }

        // 2. Check CONFIRM patterns
        for ((pattern, reason) in CONFIRM_PATTERNS) {
            if (pattern.containsMatchIn(trimmed)) {
                return CommandEvaluation(RiskLevel.CONFIRM, "敏感操作确认: $reason", pattern.pattern)
            }
        }

        // 3. Defaults to ALLOW
        return CommandEvaluation(RiskLevel.ALLOW, "安全命令或只读查询")
    }

    /**
     * Bounded output truncation for terminal stdout/stderr (T30-04).
     * If output exceeds [maxBytes], keeps [headBytes] from the beginning
     * and [tailBytes] from the end, inserting a clear summary indicator.
     */
    fun truncateOutput(
        output: String,
        maxBytes: Int = 32768,
        headBytes: Int = 16384,
        tailBytes: Int = 16384
    ): String {
        val bytes = output.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size <= maxBytes) {
            return output
        }

        val omittedBytes = bytes.size - headBytes - tailBytes
        val headStr = String(bytes, 0, headBytes, StandardCharsets.UTF_8)
        val tailStr = String(bytes, bytes.size - tailBytes, tailBytes, StandardCharsets.UTF_8)

        return "$headStr\n\n... [输出截断，共省略 $omittedBytes 字节] ...\n\n$tailStr"
    }
}
