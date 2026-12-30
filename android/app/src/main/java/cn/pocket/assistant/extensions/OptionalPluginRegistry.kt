package cn.pocket.assistant.extensions

import android.content.Context
import cn.pocket.assistant.BuildConfig

/**
 * Clean architectural boundary between Core Framework features and Optional Peripheral Plugins.
 *
 * - Core Framework (always enabled): AI Chat & Workbench Spaces/Artifacts, 60FPS Native Remote Desktop,
 *   Multi-PC AI CLI Commander, On-Device Mika Execution, Skills & MCP, Memory, Voice.
 * - Optional Plugins (disabled by default in OPEN_SOURCE_MODE; users opt-in individually):
 *   Message channels (WeChat/Feishu/Telegram), Life utilities (Parcels/Ledger), Smart Home & IR,
 *   Affiliate/Shopping tools, and Desktop Pet companion.
 */
data class OptionalPluginDescriptor(
    val id: String,
    val title: String,
    val subtitle: String,
    val permissionNote: String,
    val defaultEnabledInOpenSource: Boolean = false
)

object OptionalPluginRegistry {
    const val PLUGIN_INTEGRATIONS = "integrations"
    const val PLUGIN_LIFE_SERVICES = "life_services"
    const val PLUGIN_SMART_HOME = "smart_home"
    const val PLUGIN_AFFILIATE = "affiliate_shopping"
    const val PLUGIN_PET_COMPANION = "pet_companion"

    private const val PREFS = "pangdu_optional_plugins_v1"

    val all: List<OptionalPluginDescriptor> = listOf(
        OptionalPluginDescriptor(
            id = PLUGIN_INTEGRATIONS,
            title = "消息通道插件（微信 / 飞书 / Telegram）",
            subtitle = "将外部聊天消息接入本地 AI 与电脑指挥队列",
            permissionNote = "需要网络权限及各平台用户自配令牌"
        ),
        OptionalPluginDescriptor(
            id = PLUGIN_LIFE_SERVICES,
            title = "生活效率插件（取件码 / 自动记账 / 快捷生活）",
            subtitle = "本机通知解析与本地离线账本，默认关闭不申请通知读取权限",
            permissionNote = "仅开启后由用户手动授权通知监听"
        ),
        OptionalPluginDescriptor(
            id = PLUGIN_SMART_HOME,
            title = "智能家居与红外遥控插件",
            subtitle = "接入自建 Home Assistant 与 SmartIR 离线红外码库",
            permissionNote = "按需使用红外发射器与局域网"
        ),
        OptionalPluginDescriptor(
            id = PLUGIN_AFFILIATE,
            title = "比价与电商工具插件",
            subtitle = "支持用户自配开放平台接口的比价探测",
            permissionNote = "零内置商业推广位，需用户自填凭证"
        ),
        OptionalPluginDescriptor(
            id = PLUGIN_PET_COMPANION,
            title = "AI 伴侣桌宠插件（Pet Pack）",
            subtitle = "接收 PC 智能体完工/审批与 Mika 进度的轻量化伴侣化身",
            permissionNote = "按需开启悬浮窗，支持开源 2D/VRM 素材包",
            defaultEnabledInOpenSource = false
        )
    )

    fun defaultEnabled(pluginId: String, openSourceMode: Boolean = BuildConfig.OPEN_SOURCE_MODE): Boolean {
        if (!openSourceMode) return true
        return all.firstOrNull { it.id == pluginId }?.defaultEnabledInOpenSource ?: false
    }

    fun isEnabled(context: Context, pluginId: String, openSourceMode: Boolean = BuildConfig.OPEN_SOURCE_MODE): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains("enabled_$pluginId")) return defaultEnabled(pluginId, openSourceMode)
        return prefs.getBoolean("enabled_$pluginId", defaultEnabled(pluginId, openSourceMode))
    }

    fun setEnabled(context: Context, pluginId: String, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("enabled_$pluginId", enabled).apply()
    }
}
