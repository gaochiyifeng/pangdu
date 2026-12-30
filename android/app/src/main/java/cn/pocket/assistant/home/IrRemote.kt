package cn.pocket.assistant.home

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.abs

/** A selected setting, never a physical readback from a one-way IR appliance. */
data class IrRemoteState(val power: Boolean? = null, val mode: String? = null, val fan: String? = null,
    val temperature: Double? = null, val swing: String? = null) {
    fun json() = JSONObject().apply {
        power?.let { put("power", it) }; mode?.let { put("mode", it) }; fan?.let { put("fan", it) }
        temperature?.let { put("temperature", it) }; swing?.let { put("swing", it) }
    }
    companion object {
        fun parse(value: JSONObject): IrRemoteState {
            require(value.keys().asSequence().all { it in setOf("power", "mode", "fan", "temperature", "swing") }) { "不支持的遥控状态字段。" }
            fun string(key: String): String? = if (!value.has(key)) null else (value.get(key) as? String)
                ?.also { require(it.length in 1..100 && it.none(Char::isISOControl)) } ?: error("$key 必须是字符串。")
            val power = if (!value.has("power")) null else (value.get("power") as? Boolean ?: error("power 必须为布尔值。"))
            val temp = if (!value.has("temperature")) null else (value.get("temperature") as? Number)?.toDouble()
                ?.also { require(it.isFinite()) } ?: error("温度必须为数字。")
            return IrRemoteState(power, string("mode"), string("fan"), temp, string("swing"))
        }
    }
}

data class IrRemoteDevice(
    val id: String, val name: String, val room: String, val aliases: List<String>, val kind: String,
    val brand: String, val code: Int, val profileHash: String, val carrierHz: Int,
    val confirmedPaths: Set<String>, val allowed: Boolean, val defaultState: IrRemoteState,
    val lastSentState: IrRemoteState? = null, val lastSentAt: Long = 0,
    val stateSource: String = "not_sent", val temperatureTurnsOn: Boolean = true
) {
    fun afterEmission(state: IrRemoteState, sent: Boolean, at: Long): IrRemoteDevice =
        if (sent) copy(lastSentState = state, lastSentAt = at, stateSource = "last_sent")
        else copy(lastSentState = null, lastSentAt = 0, stateSource = "unknown")

    fun saveForNextStart(state: IrRemoteState): IrRemoteDevice = copy(defaultState = state.copy(power = true),
        lastSentState = state.copy(power = false), stateSource = "saved_only", lastSentAt = 0)

    /** Keep historical storage compatible while separating sent, manually entered and saved settings in tools. */
    fun describeState(result: JSONObject): JSONObject = result.put("state_source", stateSource)
        .put("last_sent_state", lastSentState?.takeIf { stateSource == "last_sent" }?.json() ?: JSONObject.NULL)
        .put("last_sent_at", if (stateSource == "last_sent") lastSentAt else JSONObject.NULL)
        .put("physical_confirmation", false).apply {
            if (stateSource == "user_synced") put("user_synced_state", lastSentState?.json() ?: JSONObject.NULL)
            if (stateSource == "saved_only") put("saved_state", defaultState.json())
            if (kind == "climate") put("temperature_turns_on", temperatureTurnsOn)
        }

    fun json() = JSONObject().put("id", id).put("name", name).put("room", room).put("aliases", JSONArray(aliases))
        .put("kind", kind).put("brand", brand).put("code", code).put("profile_hash", profileHash).put("carrier_hz", carrierHz)
        .put("confirmed_paths", JSONArray(confirmedPaths.toList())).put("allowed", allowed).put("default_state", defaultState.json())
        .put("last_sent_state", lastSentState?.json() ?: JSONObject.NULL).put("last_sent_at", lastSentAt)
        .put("state_source", stateSource).put("temperature_turns_on", temperatureTurnsOn)
    companion object {
        fun parse(o: JSONObject): IrRemoteDevice {
            val id = o.getString("id"); require(UUID.fromString(id).toString() == id)
            fun text(key: String, max: Int) = o.optString(key).also { require(it.length <= max && it.none(Char::isISOControl)) }
            val name = text("name", 80).also { require(it.isNotBlank()) }
            val kind = o.getString("kind").also { require(it in setOf("climate", "media_player")) }
            val hash = o.getString("profile_hash").also { require(it.matches(Regex("[a-f0-9]{64}"))) }
            fun integer(key: String): Long { val n = o.get(key); require(n is Int || n is Long); return (n as Number).toLong() }
            val code = integer("code").also { require(it in 1..999999) }.toInt()
            val hz = integer("carrier_hz").also { require(it in 10000..100000) }.toInt()
            val confirmed = o.getJSONArray("confirmed_paths").let { a -> require(a.length() in 1..20); (0 until a.length()).map { a.getString(it).also { p -> require(p.length <= 500) } }.toSet() }
            val aliases = o.optJSONArray("aliases")?.let { a -> require(a.length() <= 12); (0 until a.length()).map { a.getString(it).also { s -> require(s.length in 1..80 && s.none(Char::isISOControl)) } } }.orEmpty()
            val at = integer("last_sent_at").also { require(it >= 0) }
            val source = o.optString("state_source", "not_sent").also { require(it in setOf("not_sent", "last_sent", "user_synced", "unknown", "saved_only")) }
            require(o.get("allowed") is Boolean)
            return IrRemoteDevice(id, name, text("room", 80), aliases, kind, text("brand", 100), code, hash, hz, confirmed,
                o.getBoolean("allowed"), IrRemoteState.parse(o.getJSONObject("default_state")),
                o.optJSONObject("last_sent_state")?.let(IrRemoteState::parse), at, source, o.optBoolean("temperature_turns_on", true))
        }
    }
}

data class IrStateCommand(val path: String, val state: IrRemoteState)
data class IrRemotePlan(val command: SmartIrCommand?, val state: IrRemoteState, val savedOnly: Boolean = false)

/** Immutable full preset. Large waveforms live outside the small encrypted settings payload. */
data class IrRemoteProfile(val kind: String, val code: Int, val manufacturer: String, val models: List<String>,
    val unit: String, val commands: List<SmartIrCommand>, val rejected: List<String>) {
    private val controls by lazy { if (kind == "media_player") IrMediaPower.controls(commands) else commands }
    val states: List<IrStateCommand> by lazy { if (kind != "climate") emptyList() else commands.mapNotNull { c ->
        val p = c.path.split('/')
        if (p.size !in 3..4 || p[0] !in setOf("cool", "heat", "auto", "heat_cool", "dry", "fan_only")) return@mapNotNull null
        val temp = p.last().toDoubleOrNull()
        // SmartIR permits named placeholders (e.g. "default") in modes without temperature.
        if (temp == null && p.last() !in setOf("default", "none")) return@mapNotNull null
        if (temp != null && (!temp.isFinite() || temp !in -30.0..130.0)) return@mapNotNull null
        IrStateCommand(c.path, IrRemoteState(true, p[0], p[1], temp, p.takeIf { it.size == 4 }?.get(2)))
    } }
    fun defaultState(confirmed: Set<String>): IrRemoteState = states.filter { it.path in confirmed }.firstOrNull()?.state
        ?: states.minWithOrNull(compareBy<IrStateCommand>({ if (it.state.mode == "cool") 0 else 1 },
            { abs((it.state.temperature ?: 26.0) - if (unit == "F") 78.0 else 26.0) }, { it.path }))?.state ?: IrRemoteState()
    /** Reconcile the panel with the most recently persisted manual or AI setting. */
    fun panelState(device: IrRemoteDevice): IrRemoteState {
        val saved = device.lastSentState.takeIf { device.stateSource in setOf("last_sent", "user_synced", "saved_only") }
        if (saved != null && saved.mode != null && states.any { it.state.copy(power = saved.power) == saved }) return saved
        val fallback = device.defaultState.takeIf { it.mode != null && states.any { state -> state.state.copy(power = it.power) == it } }
            ?: defaultState(device.confirmedPaths)
        return if (saved?.power == false) fallback.copy(power = false) else fallback
    }
    fun actions(): List<SmartIrCommand> { val paths = states.map { it.path }.toSet(); return controls.filter { it.path !in paths } }
    fun capabilities(offset: Int = 0): JSONObject {
        require(offset in 0..6000) { "分页位置不正确。" }
        val actions = actions()
        return JSONObject().put("temperature_unit", unit).put("offset", offset).put("page_size", 128).put("combinations_total", states.size)
            .put("commands_total", actions.size).put("next_offset", if (maxOf(states.size, actions.size) > offset + 128) offset + 128 else JSONObject.NULL)
            .put("combinations", JSONArray(states.drop(offset).take(128).map {
        it.state.json().put("path", it.path)
    })).put("commands", JSONArray(actions.drop(offset).take(128).map { JSONObject().put("command", it.path).put("label", it.label) }))
        .put("decoded_commands", commands.size).put("rejected_commands", rejected.size)
    }
    fun matchingReady(confirmed: Set<String>): Boolean {
        if (confirmed.isEmpty() || confirmed.any { p -> commands.none { it.path == p } }) return false
        if (kind == "climate" && states.isNotEmpty()) {
            if (states.none { it.path in confirmed }) return false
            val off = direct(setOf("off", "power_off", "poweroff"))
            if (off != null && off.path !in confirmed) return false
        }
        return true
    }
    fun direct(names: Set<String>) = controls.firstOrNull { it.path.lowercase() in names }
    fun plan(device: IrRemoteDevice, change: JSONObject): IrRemotePlan {
        val keys = change.keys().asSequence().toSet()
        val previous = panelState(device)
        fun setting(exact: IrStateCommand, explicitOn: Boolean): IrRemotePlan {
            if (previous.power == false && !explicitOn && !device.temperatureTurnsOn)
                return IrRemotePlan(null, exact.state.copy(power = false), savedOnly = true)
            return IrRemotePlan(controls.single { it.path == exact.path }, exact.state)
        }
        if ("command" in keys) {
            require(keys == setOf("command")) { "按键与参数设定应分开发送。" }
            val c = controls.singleOrNull { it.path == change.getString("command") } ?: error("遥控器没有这个按键。")
            states.singleOrNull { it.path == c.path }?.let { return setting(it, explicitOn = false) }
            val s = when (c.path.lowercase()) {
                "off", "power_off", "poweroff" -> previous.copy(power = false)
                "on", "power_on", "poweron" -> previous.copy(power = true)
                else -> IrRemoteState()
            }
            return IrRemotePlan(c, s)
        }
        require(keys.isNotEmpty()) { "请提供开关、温度、模式、风速或按键。" }
        val requested = IrRemoteState.parse(change)
        if (requested.power == false) {
            require(keys == setOf("power")) { "关闭与其他设定请分开执行。" }
            return IrRemotePlan(direct(setOf("off", "power_off", "poweroff")) ?: error("方案没有绝对关机键；电源切换键需要明确调用，不能保证关机。"), previous.copy(power = false))
        }
        if (kind != "climate" || states.isEmpty()) {
            require(keys == setOf("power") && requested.power == true) { "该设备请使用公布的具体按键。" }
            return IrRemotePlan(direct(setOf("on", "power_on", "poweron")) ?: error("方案没有绝对开机键，请明确使用电源切换键。"), previous.copy(power = true))
        }
        val target = IrRemoteState(true, requested.mode ?: previous.mode, requested.fan ?: previous.fan,
            requested.temperature ?: previous.temperature, requested.swing ?: previous.swing)
        val exact = states.singleOrNull { it.state == target }
            ?: error("码库没有这个温度、模式、风速与扫风组合，请使用设备公布的有效组合；未发送信号。")
        return setting(exact, explicitOn = requested.power == true)
    }
    fun json(): JSONObject = JSONObject().put("version", 1).put("kind", kind).put("code", code)
        .put("manufacturer", manufacturer).put("models", JSONArray(models)).put("unit", unit)
        .put("commands", JSONArray(commands.map { JSONObject().put("path", it.path).put("label", it.label).put("pattern", JSONArray(it.pattern)) }))
        .put("rejected", JSONArray(rejected))
    companion object {
        const val MAX_BYTES = 16 * 1024 * 1024
        fun from(preset: SmartIrPreset) = IrRemoteProfile(preset.entry.kind.directory, preset.entry.code, preset.manufacturer,
            preset.models, preset.temperatureUnit, preset.commands, preset.rejected).also { validate(it) }
        fun parse(text: String): IrRemoteProfile {
            require(text.toByteArray().size <= MAX_BYTES)
            val o = JSONObject(text); require(o.getInt("version") == 1)
            val a = o.getJSONArray("commands"); require(a.length() in 1..6000)
            val commands = (0 until a.length()).map { i -> val c = a.getJSONObject(i); val p = c.getJSONArray("pattern")
                require(p.length() in 2..4096)
                SmartIrCommand(c.getString("path"), c.getString("label"), (0 until p.length()).map { j ->
                    val n = p.get(j); require(n is Int); n as Int
                }) }
            fun strings(key: String) = o.getJSONArray(key).let { list -> (0 until list.length()).map { list.getString(it) } }
            return IrRemoteProfile(o.getString("kind"), o.getInt("code"), o.getString("manufacturer"), strings("models"),
                o.getString("unit"), commands, strings("rejected")).also(::validate)
        }
        fun hash(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        private fun validate(p: IrRemoteProfile) {
            require(p.kind in setOf("climate", "media_player") && p.code in 1..999999 && p.unit in setOf("C", "F"))
            require(p.commands.size in 1..6000 && p.commands.map { it.path }.distinct().size == p.commands.size)
            p.commands.forEach { require(it.path.length in 1..500 && it.label.length <= 180 && it.path.none(Char::isISOControl))
                require(it.pattern.size in 2..4096 && it.pattern.all { v -> v in 1..1_000_000 } && it.pattern.sumOf { v -> v.toLong() } < 2_000_000) }
        }
    }
}
