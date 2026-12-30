package cn.pocket.assistant.device

import org.json.JSONObject

/** Vendor version properties are optional, never infer a firmware release from the retail brand. */
internal data class RomInfo(val guide: BackgroundGuide, val name: String, val version: String, val android: String) {
    val label: String get() = listOfNotNull(
        name.takeUnless { guide == BackgroundGuide.ANDROID },
        version.takeIf { it.isNotEmpty() },
        "Android $android"
    ).joinToString(" · ")

    companion object {
        val propertyKeys = mapOf(
            BackgroundGuide.VIVO to listOf("ro.vivo.os.name", "ro.vivo.os.version"),
            BackgroundGuide.OPPO to listOf("ro.oxygen.version", "ro.build.version.opporom"),
            BackgroundGuide.XIAOMI to listOf("ro.mi.os.version.name", "ro.miui.ui.version.name"),
            BackgroundGuide.HONOR to listOf("ro.build.version.magic"),
            BackgroundGuide.HUAWEI to listOf("hw_sc.build.platform.version", "ro.build.version.emui"),
            BackgroundGuide.SAMSUNG to listOf("ro.build.version.oneui")
        )

        fun detect(manufacturer: String, brand: String, model: String, android: String,
                   properties: Map<String, String> = emptyMap()): RomInfo {
            fun read(key: String) = properties[key]?.trim().orEmpty()
                .takeIf { it.length in 1..48 && it.all { c -> c.isLetterOrDigit() || c in ". _-" } && !it.equals("unknown", true) }.orEmpty()
            val guide = BackgroundGuide.identify(manufacturer, brand, model)
            val property = propertyKeys[guide].orEmpty().filterNot { it == "ro.vivo.os.name" }
                .firstOrNull { read(it).isNotEmpty() }
            val raw = property?.let(::read).orEmpty()
            val system = when (property) {
                "ro.vivo.os.version" -> when {
                    read("ro.vivo.os.name").contains("funtouch", true) -> "Funtouch OS"
                    read("ro.vivo.os.name").contains("origin", true) || raw.contains("origin", true) ||
                        brand.equals("iqoo", true) -> "OriginOS"
                    else -> guide.label
                }
                "ro.oxygen.version" -> "OxygenOS"
                "ro.build.version.opporom" -> if (raw.contains("oxygen", true)) "OxygenOS" else "ColorOS"
                "ro.mi.os.version.name" -> "HyperOS"
                "ro.miui.ui.version.name" -> "MIUI"
                "ro.build.version.magic" -> "MagicOS"
                "hw_sc.build.platform.version" -> "HarmonyOS"
                "ro.build.version.emui" -> "EMUI"
                "ro.build.version.oneui" -> "One UI"
                else -> guide.label
            }
            val number = raw.toIntOrNull()
            val version = if (system == "One UI" && number != null && number in 10000..999999)
                "${number / 10000}.${number / 100 % 100}"
            else Regex("[0-9]+(?:\\.[0-9]+){0,4}").find(raw)?.value.orEmpty()
            return RomInfo(guide, system, version, android)
        }
    }
}

internal enum class GuideStep(val title: String) {
    START("自启动"), POWER("后台活动"), RECENTS("最近任务中锁定"), RESTRICTED("受限制的设置"),
    BATTERY("电池优化豁免"), NOTIFICATIONS("任务通知"), OVERLAY("悬浮窗")
}

internal data class GuideItem(val step: GuideStep, val hint: String, val candidates: List<String> = emptyList())

internal fun vendorSteps(guide: BackgroundGuide, sdk: Int, source: String): List<GuideItem> {
    val configured = runCatching { JSONObject(source).getJSONArray(guide.name) }.getOrNull()
    val manual = runCatching {
        List(configured?.length() ?: 0) { i ->
            val item = requireNotNull(configured).getJSONObject(i)
            val step = GuideStep.valueOf(item.getString("step"))
            require(step in setOf(GuideStep.START, GuideStep.POWER, GuideStep.RECENTS))
            val hint = item.getString("hint")
            require(hint.isNotBlank())
            val entries = item.optJSONArray("targets")
            val targets = List(entries?.length() ?: 0) { index ->
                requireNotNull(entries).getString(index).also {
                    require(it.matches(Regex("[a-zA-Z0-9_.]+/[a-zA-Z0-9_.]+")))
                }
            }
            GuideItem(step, hint, targets)
        }.also { items -> require(items.isNotEmpty() && items.distinctBy { it.step }.size == items.size) }
    }.getOrElse { listOf(GuideItem(GuideStep.POWER, guide.hints)) }
    return manual + listOfNotNull(
        if (sdk >= 33) GuideItem(GuideStep.RESTRICTED, "仅在系统阻止无障碍时，先核对安装来源，再到应用信息查看限制。未遇到限制可跳过。") else null,
        GuideItem(GuideStep.BATTERY, "长任务中断时，可在电池优化列表查找胖嘟。"),
        GuideItem(GuideStep.NOTIFICATIONS, "显示任务进度和停止按钮。"),
        GuideItem(GuideStep.OVERLAY, "桌宠和悬浮小窗需要此项。")
    )
}

internal data class AccessChange(val enabled: Boolean, val at: Long)

internal fun recentAccessEvents(records: List<AccessChange>, now: Long): List<AccessChange> =
    records.filter { it.at in (now - 86_400_000L)..now }.sortedBy { it.at }.takeLast(64)

internal fun recordAccessChange(records: List<AccessChange>, previous: Boolean?, enabled: Boolean, now: Long): List<AccessChange> =
    recentAccessEvents(if (previous != null && previous != enabled) records + AccessChange(enabled, now) else records, now)
