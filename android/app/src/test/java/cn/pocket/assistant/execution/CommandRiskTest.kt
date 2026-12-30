package cn.pocket.assistant.execution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandRiskTest {

    @Test
    fun testRejectDestructiveCommands() {
        val rejectCases = listOf(
            "rm -rf /",
            "rm -rf /*",
            "rm -r -f /system",
            "rm -rf /data/local/tmp/../../data",
            "mkfs.ext4 /dev/block/bootdevice/by-name/userdata",
            "dd if=/dev/zero of=/dev/block/mmcblk0p1",
            ":(){ :|:& };:",
            "echo 1 > /dev/sda",
            "chmod -R 777 /",
            "reboot recovery",
            "fastboot flash boot boot.img"
        )

        for (cmd in rejectCases) {
            val eval = CommandRisk.evaluate(cmd)
            assertEquals("Expected REJECT for '$cmd', got ${eval.level} (${eval.reason})", RiskLevel.REJECT, eval.level)
        }
    }

    @Test
    fun testConfirmSensitiveCommands() {
        val confirmCases = listOf(
            "rm myfile.txt",
            "mv old.txt new.txt",
            "pkill -9 com.example.app",
            "kill -9 12345",
            "reboot",
            "pm uninstall com.example.app",
            "settings put global airplane_mode_on 1",
            "iptables -F",
            "git reset --hard HEAD~1",
            "git push origin main --force",
            "chmod +x script.sh",
            "chown user:user file"
        )

        for (cmd in confirmCases) {
            val eval = CommandRisk.evaluate(cmd)
            assertEquals("Expected CONFIRM for '$cmd', got ${eval.level} (${eval.reason})", RiskLevel.CONFIRM, eval.level)
        }
    }

    @Test
    fun testAllowHarmlessCommands() {
        val allowCases = listOf(
            "ls -la",
            "echo 'Hello world'",
            "cat /proc/cpuinfo",
            "grep -r 'TODO' .",
            "pwd",
            "date +%Y-%m-%d",
            "whoami",
            "uname -a",
            "ps -ef",
            "df -h",
            "git status",
            "git log -n 5",
            "git diff"
        )

        for (cmd in allowCases) {
            val eval = CommandRisk.evaluate(cmd)
            assertEquals("Expected ALLOW for '$cmd', got ${eval.level}", RiskLevel.ALLOW, eval.level)
        }
    }

    @Test
    fun testOutputTruncationUnderBudget() {
        val shortOutput = "Line 1\nLine 2\nLine 3"
        val truncated = CommandRisk.truncateOutput(shortOutput, maxBytes = 100)
        assertEquals(shortOutput, truncated)
    }

    @Test
    fun testOutputTruncationExceedingBudget() {
        val largeOutput = "A".repeat(50_000)
        val truncated = CommandRisk.truncateOutput(largeOutput, maxBytes = 32768, headBytes = 16384, tailBytes = 16384)
        assertTrue("Truncation message should be present", truncated.contains("输出截断"))
        assertTrue("Truncation message should report omitted byte count", truncated.contains("共省略 17232 字节"))
        assertTrue("Head portion preserved", truncated.startsWith("A".repeat(100)))
        assertTrue("Tail portion preserved", truncated.endsWith("A".repeat(100)))
    }
}
