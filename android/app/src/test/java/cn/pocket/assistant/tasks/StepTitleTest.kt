package cn.pocket.assistant.tasks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StepTitleTest {
    @Test fun titlesUseActionAndSafeObjectSummaries() {
        assertEquals("打开 微信", stepTitle("phone_launch_app", """{"app_name":"微信"}"""))
        assertEquals("点击「发送」", stepTitle("click_node", """{"target":"发送"}"""))
        assertEquals("点击屏幕 (120,360)", stepTitle("click_point", """{"x":120,"y":360}"""))
        assertEquals("输入 4 个字", stepTitle("input_text", """{"text":"测试文字"}"""))
        assertEquals("读取屏幕", stepTitle("phone_observe", "{}"))
        assertEquals("截图", stepTitle("phone_screenshot", "{}"))
        assertEquals("滑动屏幕", stepTitle("phone_scroll", """{"direction":"down"}"""))
        assertEquals("返回", stepTitle("go_back", "{}"))
        assertEquals("运行 `echo hello`", stepTitle("terminal_run", """{"command":"echo hello"}"""))
        assertEquals("读取 notes.txt", stepTitle("file_read", """{"path":"docs/notes.txt"}"""))
        assertEquals("climate.living 调到 24°", stepTitle("home_control", """{"entity_id":"climate.living","service":"set_temperature","data":{"temperature":24}}"""))
        assertEquals("红外：power", stepTitle("ir_transmit", """{"command_id":"power"}"""))
        assertEquals("发消息给 项目群", stepTitle("message_send", """{"target_name":"项目群"}"""))
        assertEquals("飞书 · 搜索文档", stepTitle("mcp_dynamic", """{"server_name":"飞书","tool_name":"搜索文档"}"""))
        assertEquals("读取技能「整理文件」", stepTitle("read_skill", """{"skill_name":"整理文件"}"""))
        assertEquals("分析助手：检查价格", stepTitle("delegate_analysis", """{"tasks":[{"title":"检查价格"}]}"""))
    }

    @Test fun everyRegisteredToolHasAnExplicitTitle() {
        KNOWN_TRACE_TOOLS.forEach { name ->
            val title = stepTitle(name, "{}")
            assertTrue("$name has blank title", title.isNotBlank())
            assertFalse("$name fell through to generic title", title.startsWith("使用 "))
            assertFalse("$name used the retired fallback", title.contains("执行工具"))
        }
    }

    @Test fun privateInputAndBrokenJsonNeverLeakIntoTitle() {
        assertEquals("输入受保护内容", stepTitle("input_text", """{"text":"••••"}"""))
        val malformed = stepTitle("terminal_run", "{broken secret-command")
        assertFalse(malformed.contains("secret-command"))
        assertEquals("运行 `命令`", malformed)
    }

    @Test fun kindsCoverEveryWorkflowCategory() {
        assertEquals("phone", toolKind("phone_tap"))
        assertEquals("terminal", toolKind("terminal_run"))
        assertEquals("file", toolKind("file_read"))
        assertEquals("web", toolKind("web_fetch"))
        assertEquals("home", toolKind("home_control"))
        assertEquals("message", toolKind("message_send"))
        assertEquals("mcp", toolKind("mcp_server_tool"))
        assertEquals("skill", toolKind("read_skill"))
        assertEquals("agent", toolKind("delegate_analysis"))
        assertEquals("memory", toolKind("memory_search"))
        assertEquals("other", toolKind("ask_user"))
    }
}
