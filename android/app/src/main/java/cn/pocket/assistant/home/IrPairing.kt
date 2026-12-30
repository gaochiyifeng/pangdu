package cn.pocket.assistant.home

import java.util.Locale
import kotlin.math.abs

data class IrBrand(val id: String, val label: String, val entries: List<SmartIrEntry>)
data class IrPairingAction(val path: String, val label: String, val hint: String)

/** Compare decoded pulses, retaining original paths for pairing and already saved snapshots. */
internal object IrMediaPower {
    val on = listOf("on", "power_on", "poweron")
    val off = listOf("off", "power_off", "poweroff")
    val toggle = listOf("power", "power_toggle", "powertoggle", "toggle_power", "togglepower")

    fun shared(commands: List<SmartIrCommand>): SmartIrCommand? {
        val closing = commands.filter { it.path.lowercase() in off }.map { it.pattern }.toSet()
        return commands.firstOrNull { it.path.lowercase() in on && it.pattern in closing }
    }

    fun controls(commands: List<SmartIrCommand>): List<SmartIrCommand> {
        val shared = shared(commands) ?: return commands
        val other = commands.filterNot { it.path.lowercase() in on || it.path.lowercase() in off }
        if (other.any { it.path.lowercase() in toggle }) return other
        return listOf(shared.copy(path = "power_toggle", label = "开关切换")) + other
    }
}

/** Pure planning only: choosing a brand or a candidate never sends or authorizes a command. */
object IrPairingPlanner {
    private data class BrandName(val id: String, val label: String, val aliases: List<String>)
    private fun brand(id: String, chinese: String, english: String, vararg aliases: String) =
        BrandName(id, if (chinese == english) chinese else "$chinese · $english", listOf(chinese, english, *aliases))

    private val knownBrands = listOf(
        brand("gree", "格力", "Gree"),
        brand("midea", "美的", "Midea"),
        brand("haier", "海尔", "Haier"),
        brand("hisense", "海信", "Hisense"),
        brand("aux", "奥克斯", "AUX"),
        brand("panasonic", "松下", "Panasonic"),
        brand("sony", "索尼", "Sony"),
        brand("samsung", "三星", "Samsung"),
        brand("philips", "飞利浦", "Philips"),
        brand("daikin", "大金", "Daikin"),
        brand("mitsubishi-electric", "三菱电机", "Mitsubishi Electric"),
        brand("mitsubishi-heavy", "三菱重工", "Mitsubishi Heavy Industries", "Mitsubishi Heavy"),
        brand("mitsubishi", "三菱", "Mitsubishi"),
        brand("toshiba", "东芝", "Toshiba"),
        brand("hitachi", "日立", "Hitachi"),
        brand("xiaomi", "小米", "Xiaomi"),
        brand("changhong", "长虹", "Changhong"),
        brand("tcl", "TCL", "TCL"),
        brand("skyworth", "创维", "Skyworth"),
        brand("konka", "康佳", "Konka"),
        brand("chigo", "志高", "Chigo"),
        brand("galanz", "格兰仕", "Galanz"),
        brand("kelon", "科龙", "Kelon"),
        brand("sharp", "夏普", "Sharp"),
        brand("lg", "乐金", "LG"),
        brand("fujitsu", "富士通", "Fujitsu"),
        brand("carrier", "开利", "Carrier"),
        brand("sanyo", "三洋", "Sanyo"),
        brand("whirlpool", "惠而浦", "Whirlpool"),
        brand("electrolux", "伊莱克斯", "Electrolux"),
        brand("bosch", "博世", "Bosch")
    )
    private fun normalize(value: String): String = value.lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)
    private val knownByAlias = knownBrands.flatMap { item -> item.aliases.map { normalize(it) to item } }.toMap()

    /** Search only manufacturer names/aliases. Model numbers never make an unrelated brand match. */
    fun brands(entries: List<SmartIrEntry>, query: String = ""): List<IrBrand> {
        val groups = entries.filter { normalize(it.manufacturer).isNotEmpty() }.groupBy { entry ->
            knownByAlias[normalize(entry.manufacturer)]?.id ?: "other:${normalize(entry.manufacturer)}"
        }
        val tokens = query.trim().split(Regex("\\s+")).map(::normalize).filter(String::isNotEmpty)
        return groups.mapNotNull { (id, members) ->
            val known = knownByAlias[normalize(members.first().manufacturer)]
            val label = known?.label ?: members.first().manufacturer.filterNot(Char::isISOControl).trim()
            val names = (members.map { it.manufacturer } + (known?.aliases ?: emptyList())).map(::normalize)
            if (tokens.any { token -> names.none { token in it } }) return@mapNotNull null
            // The repository places verified offline candidates before additional online entries.
            IrBrand(id, label, members.distinctBy { it.kind to it.code })
        }.sortedWith(compareBy({ it.label }, { it.id }))
    }

    /** Recognizes a small set of complete paths, never arbitrary substrings or the first code. */
    fun actions(preset: SmartIrPreset): List<IrPairingAction> {
        // Ambiguous duplicate paths cannot be safely selected by the path-only public interface.
        val commands = preset.commands.groupBy { it.path }.values.filter { it.size == 1 }.map { it.single() }
        return when (preset.entry.kind) {
            SmartIrKind.CLIMATE -> climateActions(commands)
            SmartIrKind.MEDIA_PLAYER -> mediaActions(commands)
        }.take(4)
    }

    private fun direct(commands: List<SmartIrCommand>, names: List<String>): SmartIrCommand? {
        for (name in names) commands.filter { it.path.lowercase(Locale.ROOT) == name }.minByOrNull { it.path }?.let { return it }
        return null
    }

    private data class ClimateSetting(val command: SmartIrCommand, val mode: String, val fan: String, val temperature: Double)
    private val fanPriority = listOf("auto", "on", "low", "mid", "medium", "high")

    private fun climateActions(commands: List<SmartIrCommand>): List<IrPairingAction> {
        val opening = direct(commands, listOf("on", "power_on", "poweron"))
        val closing = direct(commands, listOf("off", "power_off", "poweroff"))
        val setting = commands.mapNotNull { command ->
            val segments = command.path.split('/')
            if (segments.size != 3) return@mapNotNull null
            val mode = segments[0].lowercase(Locale.ROOT)
            val fan = segments[1].lowercase(Locale.ROOT)
            if (mode !in setOf("cool", "auto") || fan !in fanPriority) return@mapNotNull null
            // SmartIrPreset does not retain unit/swing metadata. Reject wider or ambiguous shapes.
            if (!segments[2].matches(Regex("[0-9]{2}(?:\\.[05])?"))) return@mapNotNull null
            val temperature = segments[2].toDoubleOrNull()?.takeIf { it in 16.0..32.0 } ?: return@mapNotNull null
            ClimateSetting(command, mode, fan, temperature)
        }.minWithOrNull(compareBy<ClimateSetting>(
            { if (it.mode == "cool") 0 else 1 },
            { abs(it.temperature - 26.0) },
            { fanPriority.indexOf(it.fan) },
            { it.temperature },
            { it.command.path }
        ))
        return buildList {
            opening?.let { add(IrPairingAction(it.path, "开机", "对准家电，观察是否开机；一次只测试这个按键。")) }
            setting?.let {
                val mode = if (it.mode == "cool") "制冷" else "自动模式"
                val temperature = if (it.temperature % 1.0 == 0.0) it.temperature.toInt().toString() else it.temperature.toString()
                val fan = when (it.fan) { "auto" -> "自动风速"; "low" -> "低风"; "mid", "medium" -> "中风"; "high" -> "高风"; else -> "码表指定风档" }
                add(IrPairingAction(it.command.path, "$mode $temperature°", "设定$mode、$temperature 度、$fan；观察是否响应。有些空调需先单独开机。"))
            }
            closing?.let { add(IrPairingAction(it.path, "关机", "对准家电，观察是否关机；没有反应时可试下一组。")) }
        }
    }

    private fun mediaActions(commands: List<SmartIrCommand>): List<IrPairingAction> {
        val opening = direct(commands, IrMediaPower.on)
        val closing = direct(commands, IrMediaPower.off)
        val shared = IrMediaPower.shared(commands)
        val toggle = direct(commands, IrMediaPower.toggle) ?: shared
        return buildList {
            if (toggle == null || (shared == null && opening != null && closing != null)) {
                opening?.let { add(IrPairingAction(it.path, "开机", "观察电视或音响是否开机。")) }
                closing?.let { add(IrPairingAction(it.path, "关机", "观察电视或音响是否关机。")) }
            } else {
                add(IrPairingAction(toggle.path, "开关切换", "这个按键切换当前开关状态；再次点击可能会关机。"))
            }
            direct(commands, listOf("volume_up", "volumeup"))?.let {
                add(IrPairingAction(it.path, "音量加", "设备开机后测试，观察音量是否增加。"))
            }
            direct(commands, listOf("volume_down", "volumedown"))?.let {
                add(IrPairingAction(it.path, "音量减", "设备开机后测试，观察音量是否减小。"))
            }
        }
    }

    /** 38 kHz is only a trial candidate, not a measured frequency or proof of appliance response. */
    fun command(preset: SmartIrPreset, action: IrPairingAction, alias: String, carrierHz: Int = 38000): IrCommand {
        return profile(preset, setOf(action.path), alias, carrierHz).commands.single()
    }

    /** Only confirmed actions may be saved. The caller must clear confirmations when changing presets. */
    fun profile(preset: SmartIrPreset, confirmedPaths: Set<String>, alias: String, carrierHz: Int = 38000): IrProfile {
        val available = actions(preset).map { it.path }.toSet()
        require(confirmedPaths.isNotEmpty()) { "请先测试并确认至少一个按键有反应。" }
        require(confirmedPaths.all { it in available }) { "只能保存当前配对方案中已确认有反应的按键。" }
        val shared = if (preset.entry.kind == SmartIrKind.MEDIA_PLAYER) IrMediaPower.shared(preset.commands) else null
        val labelled = if (shared == null) preset else preset.copy(commands = preset.commands.map {
            if (it.path == shared.path) it.copy(label = "开关切换") else it
        })
        return SmartIrCatalog.profile(labelled, confirmedPaths, alias, carrierHz)
    }
}
