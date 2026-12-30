package cn.pocket.assistant.device

/** Only exposes guidance. OEM-specific settings without an Android read API stay unverified. */
internal enum class BackgroundGuide(val label: String, val hints: String) {
    VIVO("iQOO / vivo", "在系统设置搜索「后台耗电管理」或「自启动」，找到胖嘟，按需要允许后台运行。"),
    OPPO("OPPO / 一加", "在系统设置搜索「应用耗电管理」或「自启动管理」，按需要检查胖嘟的后台活动。"),
    XIAOMI("小米 / Redmi", "在系统设置搜索「应用智能省电」或「自启动」，检查胖嘟的后台限制。"),
    HONOR("荣耀", "在系统设置搜索「应用启动管理」，查看胖嘟的后台活动与启动设置。"),
    HUAWEI("华为", "在兼容 Android 应用的设备上，搜索「应用启动管理」，查看胖嘟的后台运行设置。"),
    SAMSUNG("三星", "在电池设置搜索「后台使用限制」或「休眠应用」，检查胖嘟是否在休眠列表。"),
    ANDROID("Android", "在胖嘟的应用信息中找到电池或电量使用，按需检查后台运行设置。");

    companion object {
        fun identify(manufacturer: String, brand: String, model: String): BackgroundGuide {
            // Prefer a retail brand over a shared manufacturer (e.g. older Honor models).
            val values = listOf(brand, manufacturer, model).map { it.trim().lowercase() }
            for (name in values) {
                when {
                    name.startsWith("iqoo") || name.startsWith("vivo") -> return VIVO
                    name.startsWith("oppo") || name.startsWith("oneplus") || name.startsWith("realme") -> return OPPO
                    name.startsWith("xiaomi") || name.startsWith("redmi") || name.startsWith("poco") -> return XIAOMI
                    name.startsWith("honor") -> return HONOR
                    name.startsWith("huawei") -> return HUAWEI
                    name.startsWith("samsung") -> return SAMSUNG
                }
            }
            return ANDROID
        }
    }
}

internal data class BackgroundStatus(
    val restricted: Boolean?,
    val powerSaving: Boolean?,
    val exempt: Boolean
) {
    val status: String get() = when {
        restricted == true -> "系统限制了后台活动"
        powerSaving == true -> "省电模式开启中"
        restricted == null || powerSaving == null -> "部分状态需手动检查"
        !exempt -> "正在使用系统电池优化"
        else -> "系统未报告后台限制"
    }
    val detail: String get() = listOfNotNull(
        if (restricted == true) "应用后台活动受限" else null,
        if (powerSaving == true) "省电模式可能影响长任务" else null,
        if (exempt) "已豁免电池优化" else "电池优化处于默认管理"
    ).joinToString(" · ")
}

internal enum class AccessPrompt { OFF, CONNECTED, DISMISSED, OFFER }

internal fun accessPrompt(enabled: Boolean, connected: Boolean, dismissed: Boolean) = when {
    !enabled -> AccessPrompt.OFF
    connected -> AccessPrompt.CONNECTED
    dismissed -> AccessPrompt.DISMISSED
    else -> AccessPrompt.OFFER
}
