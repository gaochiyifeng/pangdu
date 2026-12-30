package cn.pocket.assistant.ui

import android.content.Context
import cn.pocket.assistant.BuildConfig
import cn.pocket.assistant.pc.PcDirectBridge
import cn.pocket.assistant.pc.RelayPoolStore

/**
 * Secret-safe AI Onboarding & Self-Hosted Setup Helper.
 *
 * Security guardrails:
 * 1. Never forwards API keys, bearer tokens, VPS passwords, or PEM private keys to cloud LLMs.
 * 2. Works 100% offline/without any LLM API key via manual setup or `pangdu://setup?...` QR import.
 * 3. Produces deterministic, user-confirmed setup plans (Plan -> Preview -> Confirm).
 */
object AiSetupGuide {
    private val pemRegex = Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----")
    private val bearerRegex = Regex("(?i)\\bBearer\\s+[A-Za-z0-9._\\-+/=]{8,}")
    private val skRegex = Regex("\\b(?:sk|pk|rk)-[A-Za-z0-9_\\-]{12,}")
    private val kvRegex = Regex("(?i)\\b(password|passwd|pwd|api_?key|secret|token)\\s*[:=]\\s*[^\\s,;\"']{4,}")

    fun sanitizeSecretsForLlm(raw: String): String {
        if (raw.isEmpty()) return ""
        return raw
            .replace(pemRegex, "<REDACTED_PRIVATE_KEY>")
            .replace(bearerRegex, "Bearer <REDACTED_TOKEN>")
            .replace(skRegex, "<REDACTED_API_KEY>")
            .replace(kvRegex, "$1=<REDACTED>")
    }

    data class SetupReadiness(
        val openSourceMode: Boolean,
        val hasSelfHostedServer: Boolean,
        val pairedPcCount: Int,
        val hasMeshPc: Boolean,
        val checklist: List<String>
    )

    fun inspectLocalReadiness(context: Context, hasReadyModel: Boolean): SetupReadiness {
        val pool = RelayPoolStore.load(context)
        val primary = pool.activePrimaryOrNull()
        val hasServer = primary != null && primary.idServer.isNotBlank() && primary.relayServer.isNotBlank()
        val pcs = PcDirectBridge.loadAllComputers(context)
        val hasMesh = pcs.any { PcDirectBridge.cachedMeshIp(context, it.id, it).isNotBlank() }

        val steps = buildList {
            if (!hasReadyModel) add("1. 填入任意兼容 OpenAI / Claude / DeepSeek / Ollama 的 API Key，激活 AI 工作台与配置向导。")
            if (!hasServer && !hasMesh) add("2. 同局域网可直接扫码连电脑；如需跨网，在自备 VPS 上运行 server/install.sh 一键部署并粘贴 pangdu://setup?... 链接（或两端安装 Tailscale 自动走 100.64.x.x 直连）。")
            if (pcs.isEmpty()) add("3. 在电脑运行 pangdu-link.exe，扫一扫首页二维码即可一次性打通 60FPS 远控、AI 总指挥和文件互传。")
            if (isEmpty()) add("✓ 核心链路已全部就绪，可直接进入 AI 工作台或 60FPS 远程桌面。")
        }
        return SetupReadiness(
            openSourceMode = BuildConfig.OPEN_SOURCE_MODE,
            hasSelfHostedServer = hasServer,
            pairedPcCount = pcs.size,
            hasMeshPc = hasMesh,
            checklist = steps
        )
    }

    /**
     * Generates a clean, secret-free prompt for the user's configured LLM so the AI can walk them through
     * configuring their own PC, self-hosted server, Tailscale Mesh, and Workbench Spaces step by step.
     */
    fun buildAiOnboardingPrompt(readiness: SetupReadiness, userGoal: String = ""): String {
        val cleanGoal = sanitizeSecretsForLlm(userGoal.trim()).ifBlank { "帮我完成个人电脑与自建服务器的一键引导配置" }
        return buildString {
            appendLine("你是胖嘟开源框架的「一键引导配置助手」。请严格遵守安全规则：不得索取用户真实密码或私钥，所有系统/服务器改动必须先输出可读计划，由用户手动确认。")
            appendLine("当前本机体检快照（已脱敏）：")
            appendLine("- 开源纯框架模式: ${readiness.openSourceMode}")
            appendLine("- 已导入自建跨网服务器: ${readiness.hasSelfHostedServer}")
            appendLine("- 已配对电脑数量: ${readiness.pairedPcCount}")
            appendLine("- 已检测到 Tailscale/Headscale Mesh 节点: ${readiness.hasMeshPc}")
            appendLine("用户诉求：$cleanGoal")
            append("请分步骤给出最简配置清单（含一键 Docker 部署命令、防火墙 3 端口检查、电脑端工作区与 AI 工作台推荐）。")
        }
    }
}
