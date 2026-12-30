package cn.pocket.assistant.home

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

data class HomeConnection(val url: String, val token: String)

data class HomeEntity(val id: String, val name: String, val state: String, val attributes: JSONObject) {
    val domain: String get() = id.substringBefore('.')
    fun publicJson(): JSONObject = JSONObject().put("entity_id", id).put("name", name).put("state", state)
        .put("attributes", JSONObject(attributes.toString()))
}

data class HomeAction(val entityId: String, val domain: String, val service: String, val data: JSONObject) {
    fun matches(entity: HomeEntity): Boolean {
        if (entity.id != entityId || entity.state in setOf("unknown", "unavailable")) return false
        return when (service) {
            "turn_off" -> entity.state == "off"
            "turn_on" -> when (domain) {
                "climate" -> entity.state in setOf("heat", "cool", "heat_cool", "auto", "dry", "fan_only")
                "media_player" -> entity.state in setOf("on", "idle", "playing", "paused", "buffering")
                else -> entity.state == "on"
            }
            "set_hvac_mode" -> entity.state == data.optString("hvac_mode")
            "set_temperature" -> if (data.has("temperature")) closeTo(entity.attributes.optDouble("temperature", Double.NaN), data.getDouble("temperature"), 0.11)
                else closeTo(entity.attributes.optDouble("target_temp_low", Double.NaN), data.getDouble("target_temp_low"), 0.11) && closeTo(entity.attributes.optDouble("target_temp_high", Double.NaN), data.getDouble("target_temp_high"), 0.11)
            "set_fan_mode" -> entity.attributes.optString("fan_mode") == data.optString("fan_mode")
            "set_swing_mode" -> entity.attributes.optString("swing_mode") == data.optString("swing_mode")
            "set_preset_mode" -> entity.attributes.optString("preset_mode") == data.optString("preset_mode")
            "set_humidity" -> closeTo(entity.attributes.optDouble("humidity", Double.NaN), data.getDouble("humidity"), 0.5)
            "volume_set" -> closeTo(entity.attributes.optDouble("volume_level", Double.NaN), data.getDouble("volume_level"), 0.015)
            "volume_mute" -> entity.attributes.opt("is_volume_muted") == data.getBoolean("is_volume_muted")
            "set_percentage" -> closeTo(entity.attributes.optDouble("percentage", Double.NaN), data.getDouble("percentage"), 0.5)
            else -> false
        }
    }
    private fun closeTo(a: Double, b: Double, tolerance: Double) = a.isFinite() && abs(a - b) <= tolerance
}

object HomePolicy {
    val domains = setOf("climate", "media_player", "light", "fan", "switch")
    private val entityPattern = Regex("[a-z_]+\\.[a-z0-9_]+")
    private val services = mapOf(
        "climate" to setOf("turn_on", "turn_off", "set_temperature", "set_hvac_mode", "set_fan_mode", "set_swing_mode", "set_preset_mode", "set_humidity"),
        "media_player" to setOf("turn_on", "turn_off", "volume_set", "volume_mute"),
        "light" to setOf("turn_on", "turn_off"),
        "fan" to setOf("turn_on", "turn_off", "set_percentage"),
        "switch" to setOf("turn_on", "turn_off")
    )
    private val attributeKeys = setOf("friendly_name", "supported_features", "assumed_state", "temperature", "current_temperature",
        "min_temp", "max_temp", "target_temp_step", "temperature_unit", "target_temp_low", "target_temp_high", "hvac_modes", "hvac_action", "fan_modes", "fan_mode",
        "swing_modes", "swing_mode", "preset_modes", "preset_mode", "humidity", "current_humidity", "min_humidity", "max_humidity",
        "volume_level", "is_volume_muted", "percentage", "percentage_step", "device_class")

    fun endpoint(value: String): HttpUrl {
        require(value.length <= 2048 && !value.contains('\\')) { "Home Assistant 地址不正确。" }
        val parsed = value.trim().toHttpUrlOrNull() ?: throw IllegalArgumentException("请输入有效的 HTTPS 地址。")
        require(parsed.isHttps) { "本版只连接 HTTPS Home Assistant；请先配置可信证书。" }
        require(parsed.username.isEmpty() && parsed.password.isEmpty() && parsed.query == null && parsed.fragment == null) {
            "地址不能包含用户名、密码、查询参数或片段。"
        }
        require(parsed.encodedPath.split('/').none { it == "." || it == ".." }) { "地址路径不正确。" }
        return parsed.newBuilder().encodedPath(parsed.encodedPath.trimEnd('/') + "/").build()
    }

    fun connection(url: String, token: String): HomeConnection {
        require(token.length in 10..4096 && token.none { it.isWhitespace() || it.code < 32 }) { "请输入有效的 Home Assistant 长期访问令牌。" }
        return HomeConnection(endpoint(url).toString(), token)
    }

    fun validEntityId(id: String): Boolean = id.length <= 160 && entityPattern.matches(id) && id.substringBefore('.') in domains

    fun parseEntity(json: JSONObject): HomeEntity? {
        val id = json.optString("entity_id")
        if (!validEntityId(id)) return null
        val raw = json.optJSONObject("attributes") ?: JSONObject()
        val attrs = JSONObject()
        attributeKeys.forEach { key ->
            if (raw.has(key) && raw.get(key).toString().length <= 1500) attrs.put(key, raw.get(key))
        }
        return HomeEntity(id, raw.optString("friendly_name", id).take(100), json.optString("state", "unknown").take(100), attrs)
    }

    fun parseServices(json: JSONArray): Set<String> = buildSet {
        for (i in 0 until json.length()) {
            val obj = json.optJSONObject(i) ?: continue
            val domain = obj.optString("domain")
            if (domain !in domains) continue
            val available = obj.optJSONObject("services") ?: continue
            services.getValue(domain).forEach { if (available.has(it)) add("$domain.$it") }
        }
    }

    fun availableActions(entity: HomeEntity, available: Set<String>): List<String> = services[entity.domain].orEmpty()
        .filter { "${entity.domain}.$it" in available && featureAllows(entity, it) }

    /** Device-published climate modes, in the same order used by its capability list. */
    fun availableHvacModes(entity: HomeEntity): List<String> {
        if (entity.domain != "climate") return emptyList()
        val values = entity.attributes.optJSONArray("hvac_modes") ?: return emptyList()
        val supported = setOf("off", "heat", "cool", "heat_cool", "auto", "dry", "fan_only")
        return (0 until values.length()).map { values.optString(it) }.filter { it in supported }.distinct()
    }

    /** Retain the user's choice only while it remains supported by the selected device. */
    fun effectiveHvacMode(entity: HomeEntity, requested: String): String {
        val modes = availableHvacModes(entity)
        return requested.takeIf { it in modes }
            ?: entity.state.takeIf { it in modes }
            ?: modes.firstOrNull().orEmpty()
    }

    private fun featureAllows(entity: HomeEntity, service: String): Boolean {
        if (service == "set_hvac_mode" && entity.attributes.optJSONArray("hvac_modes")?.length().let { it == null || it == 0 }) return false
        val list = when (service) { "set_fan_mode" -> "fan_modes"; "set_swing_mode" -> "swing_modes"; "set_preset_mode" -> "preset_modes"; else -> null }
        if (list != null && (entity.attributes.optJSONArray(list)?.length() ?: 0) == 0) return false
        val bit = when (entity.domain to service) {
            "climate" to "set_temperature" -> if (entity.state == "heat_cool") 2L else 1L
            "climate" to "set_fan_mode" -> 8L
            "climate" to "set_swing_mode" -> 32L
            "climate" to "set_preset_mode" -> 16L
            "climate" to "set_humidity" -> 4L
            "climate" to "turn_off" -> 128L
            "climate" to "turn_on" -> 256L
            "media_player" to "volume_set" -> 4L
            "media_player" to "volume_mute" -> 8L
            "media_player" to "turn_on" -> 128L
            "media_player" to "turn_off" -> 256L
            "fan" to "set_percentage" -> 1L
            "fan" to "turn_on" -> 32L
            "fan" to "turn_off" -> 16L
            else -> 0L
        }
        return bit == 0L || (entity.attributes.optLong("supported_features", 0) and bit) != 0L
    }

    fun action(entity: HomeEntity, service: String, input: JSONObject, available: Set<String>): HomeAction {
        require(validEntityId(entity.id) && service in availableActions(entity, available)) { "该设备未提供此受支持操作。" }
        val allowed = when (service) {
            "set_temperature" -> if (entity.state == "heat_cool") setOf("target_temp_low", "target_temp_high") else setOf("temperature")
            "set_hvac_mode" -> setOf("hvac_mode")
            "set_fan_mode" -> setOf("fan_mode")
            "set_swing_mode" -> setOf("swing_mode")
            "set_preset_mode" -> setOf("preset_mode")
            "set_humidity" -> setOf("humidity")
            "volume_set" -> setOf("volume_level")
            "volume_mute" -> setOf("is_volume_muted")
            "set_percentage" -> setOf("percentage")
            else -> emptySet()
        }
        require(input.keys().asSequence().toSet() == allowed) { "操作参数与允许的字段不一致。" }
        val data = JSONObject().put("entity_id", entity.id)
        when (service) {
            "set_temperature" -> {
                val min = entity.attributes.optDouble("min_temp", Double.NaN)
                val max = entity.attributes.optDouble("max_temp", Double.NaN)
                require(min.isFinite() && max.isFinite() && min <= max) { "设备未公布有效温度范围。" }
                val step = entity.attributes.optDouble("target_temp_step", Double.NaN)
                allowed.forEach { key ->
                    val v = number(input, key)
                    require(v in min..max) { "目标温度必须在设备公布的范围内。" }
                    if (step.isFinite() && step > 0) {
                        val count = (v - min) / step
                        require(abs(count - kotlin.math.round(count)) < 0.001) { "目标温度不符合设备公布的调温步长。" }
                    }
                    data.put(key, v)
                }
                if (entity.state == "heat_cool") require(data.getDouble("target_temp_low") <= data.getDouble("target_temp_high")) { "温度下限不能高于上限。" }
            }
            "set_fan_mode", "set_swing_mode", "set_preset_mode" -> {
                val field = allowed.single()
                val v = input.get(field) as? String ?: throw IllegalArgumentException("$field 必须为字符串。")
                val choices = entity.attributes.optJSONArray("${field}s") ?: JSONArray()
                require((0 until choices.length()).any { choices.optString(it) == v }) { "设备未公布此选项。" }
                data.put(field, v)
            }
            "set_humidity" -> {
                val v = number(input, "humidity")
                val min = entity.attributes.optDouble("min_humidity", Double.NaN)
                val max = entity.attributes.optDouble("max_humidity", Double.NaN)
                require(min.isFinite() && max.isFinite() && v in min..max && v == v.toInt().toDouble()) { "湿度需要设备公布范围内的整数。" }
                data.put("humidity", v.toInt())
            }
            "set_hvac_mode" -> {
                val value = input.opt("hvac_mode") as? String ?: throw IllegalArgumentException("hvac_mode 必须是字符串。")
                val modes = entity.attributes.optJSONArray("hvac_modes") ?: JSONArray()
                require(value in setOf("off", "heat", "cool", "heat_cool", "auto", "dry", "fan_only") && (0 until modes.length()).any { modes.optString(it) == value }) { "设备未公布该空调模式。" }
                data.put("hvac_mode", value)
            }
            "volume_set" -> {
                val value = number(input, "volume_level")
                require(value in 0.0..1.0) { "音量必须在 0 到 1 之间。" }
                data.put("volume_level", value)
            }
            "volume_mute" -> {
                require(input.opt("is_volume_muted") is Boolean) { "静音参数必须是布尔值。" }
                data.put("is_volume_muted", input.getBoolean("is_volume_muted"))
            }
            "set_percentage" -> {
                val value = number(input, "percentage")
                require(value in 0.0..100.0 && value == value.toInt().toDouble()) { "风速百分比必须是 0 到 100 的整数。" }
                data.put("percentage", value.toInt())
            }
        }
        return HomeAction(entity.id, entity.domain, service, data)
    }

    private fun number(obj: JSONObject, key: String): Double {
        val value = (obj.opt(key) as? Number)?.toDouble() ?: throw IllegalArgumentException("$key 必须是数字。")
        require(value.isFinite()) { "参数必须是有限数字。" }
        return value
    }
}

data class IrCommand(val id: String, val name: String, val carrierHz: Int, val pattern: List<Int>) {
    fun json(): JSONObject = JSONObject().put("id", id).put("name", name).put("carrier_hz", carrierHz).put("pattern_us", JSONArray(pattern))
}
data class IrProfile(val name: String, val commands: List<IrCommand>) {
    fun json(): JSONObject = JSONObject().put("version", 1).put("name", name).put("commands", JSONArray(commands.map { it.json() }))
}

object IrProfileParser {
    const val MAX_BYTES = 256 * 1024
    fun parse(text: String): IrProfile {
        require(text.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) { "红外码表不能超过 256 KB。" }
        val root = JSONObject(text)
        require(root.keys().asSequence().toSet() == setOf("version", "name", "commands") && root.opt("version") == 1) { "需要 version=1 的胖嘟原始红外码表。" }
        val name = root.getString("name").trim()
        require(name.length in 1..80) { "码表名称长度应为 1 到 80 字。" }
        val list = root.getJSONArray("commands")
        require(list.length() in 1..100) { "每个码表应包含 1 到 100 条明确命令。" }
        val seen = mutableSetOf<String>()
        val commands = (0 until list.length()).map { index ->
            val item = list.getJSONObject(index)
            require(item.keys().asSequence().toSet() == setOf("id", "name", "carrier_hz", "pattern_us")) { "红外命令字段不正确。" }
            val id = item.getString("id")
            val label = item.getString("name").trim()
            require(Regex("[a-z][a-z0-9_]{0,63}").matches(id) && seen.add(id)) { "命令 ID 必须唯一，且由小写字母、数字和下划线组成。" }
            require(label.length in 1..80) { "命令名称长度应为 1 到 80 字。" }
            val frequency = exactInt(item.opt("carrier_hz"))
            require(frequency in 10_000..100_000) { "载波频率须在 10000 到 100000 Hz 之间。" }
            val raw = item.getJSONArray("pattern_us")
            require(raw.length() in 2..4096) { "原始时序应包含 2 到 4096 个脉冲/间隔。" }
            val pattern = (0 until raw.length()).map { exactInt(raw.get(it)) }
            require(pattern.all { it in 1..1_000_000 } && pattern.sumOf { it.toLong() } < 2_000_000L) { "时序必须为正微秒整数，总时长必须小于 2 秒。" }
            IrCommand(id, label, frequency, pattern)
        }
        return IrProfile(name, commands)
    }
    private fun exactInt(value: Any?): Int {
        require(value is Number && value.toDouble().isFinite() && value.toDouble() == value.toInt().toDouble()) { "红外时序和频率必须是整数。" }
        return value.toInt()
    }
}
