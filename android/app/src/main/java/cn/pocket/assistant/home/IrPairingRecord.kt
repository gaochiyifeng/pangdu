package cn.pocket.assistant.home

import java.util.UUID

/** A user's local confirmation of these exact stored commands, not physical readback. */
data class IrPairedDevice(
    val id: String,
    val name: String,
    val kind: String,
    val brand: String,
    val code: Int,
    val commandIds: Set<String>,
    val confirmedAt: Long
)

/** Pure state transitions: a pairing never inherits another device's commands or permissions. */
internal object IrPairingRecords {
    private val commandId = Regex("[a-z][a-z0-9_]{0,63}")
    private const val MAX_DEVICES = 100

    fun validate(record: IrPairedDevice): IrPairedDevice {
        require(runCatching { UUID.fromString(record.id).toString() == record.id }.getOrDefault(false)) { "配对设备标识必须是有效的 UUID。" }
        require(record.kind in setOf("climate", "media_player")) { "配对设备类型不受支持。" }
        val name = record.name.trim()
        val brand = record.brand.trim()
        require(name.length in 1..80 && name.none(Char::isISOControl)) { "请填写 1 到 80 字的设备名称。" }
        require(brand.length in 1..100 && brand.none(Char::isISOControl)) { "设备品牌信息不正确。" }
        require(record.code in 1..999_999) { "码库来源编号不正确。" }
        require(record.commandIds.size in 1..100 && record.commandIds.all(commandId::matches)) { "配对记录需要有效且已确认的命令。" }
        require(record.confirmedAt > 0) { "配对记录缺少用户确认时间。" }
        return record.copy(name = name, brand = brand, commandIds = record.commandIds.toSet())
    }

    fun validateAll(records: List<IrPairedDevice>, profile: IrProfile?): List<IrPairedDevice> {
        require(records.size <= MAX_DEVICES) { "已配对设备过多。" }
        val validIds = profile?.commands?.map { it.id }?.toSet().orEmpty()
        val deviceIds = mutableSetOf<String>()
        val ownedCommands = mutableSetOf<String>()
        return records.map { item ->
            val record = validate(item)
            require(deviceIds.add(record.id)) { "配对设备标识重复。" }
            require(record.commandIds.all { it in validIds }) { "配对记录引用了不存在的红外命令。" }
            require(record.commandIds.all(ownedCommands::add)) { "不同配对设备不能共用命令标识。" }
            record
        }
    }

    fun save(stored: HomeStored, incoming: IrProfile, value: IrPairedDevice, allowAi: Boolean): HomeStored {
        val profile = IrProfileParser.parse(incoming.json().toString())
        val record = validate(value)
        val incomingIds = profile.commands.map { it.id }.toSet()
        require(record.commandIds == incomingIds) { "只能保存这次已确认的命令；配对记录必须与待保存按键完全一致。" }
        val records = validateAll(stored.pairedIrDevices, stored.irProfile)
        val existing = stored.irProfile?.commands?.associateBy { it.id }.orEmpty()
        val savedRecord = records.singleOrNull { it.id == record.id }
        if (savedRecord != null) {
            // An identical repeated save is harmless. Editing a saved pairing requires pairing again.
            require(savedRecord == record && profile.commands.all { existing[it.id] == it }) { "此配对设备已保存且内容不同，请保留原设备并重新配对。" }
            return stored.copy(allowedIr = if (allowAi) stored.allowedIr + incomingIds else stored.allowedIr - incomingIds)
        }
        require(records.size < MAX_DEVICES) { "已配对设备过多。" }
        require(incomingIds.none { it in existing }) { "按键标识与已有设备或导入命令冲突，未覆盖任何命令。请更换设备名称后重新配对。" }
        val merged = IrProfileParser.parse(IrProfile("我的家电", stored.irProfile?.commands.orEmpty() + profile.commands).json().toString())
        return stored.copy(irProfile = merged,
            allowedIr = if (allowAi) stored.allowedIr + incomingIds else stored.allowedIr - incomingIds,
            pairedIrDevices = records + record)
    }

    fun authorize(stored: HomeStored, id: String, allowed: Boolean): HomeStored {
        val record = validateAll(stored.pairedIrDevices, stored.irProfile).singleOrNull { it.id == id }
            ?: throw IllegalArgumentException("配对设备不存在或已失效，请重新配对。")
        return stored.copy(allowedIr = if (allowed) stored.allowedIr + record.commandIds else stored.allowedIr - record.commandIds)
    }

    fun remove(stored: HomeStored, id: String): HomeStored {
        val records = validateAll(stored.pairedIrDevices, stored.irProfile)
        val record = records.singleOrNull { it.id == id } ?: return stored
        val commands = stored.irProfile?.commands.orEmpty().filterNot { it.id in record.commandIds }
        return stored.copy(irProfile = commands.takeIf { it.isNotEmpty() }?.let { stored.irProfile!!.copy(commands = it) },
            allowedIr = stored.allowedIr - record.commandIds, pairedIrDevices = records.filterNot { it.id == id })
    }

    fun mergeImport(stored: HomeStored, incoming: IrProfile, append: Boolean): HomeStored {
        val validated = IrProfileParser.parse(incoming.json().toString())
        if (!append) return stored.copy(irProfile = validated, allowedIr = emptySet(), pairedIrDevices = emptyList())
        val previous = stored.irProfile?.commands?.associateBy { it.id }.orEmpty()
        val profile = IrProfileParser.parse(IrProfile("我的家电", (stored.irProfile?.commands.orEmpty() + validated.commands)
            .associateBy { it.id }.values.toList()).json().toString())
        val unchanged = profile.commands.filter { previous[it.id] == it }.map { it.id }.toSet()
        return stored.copy(irProfile = profile, allowedIr = stored.allowedIr.intersect(unchanged),
            pairedIrDevices = prune(stored.pairedIrDevices, unchanged))
    }

    fun removeCommand(stored: HomeStored, id: String): HomeStored {
        val commands = stored.irProfile?.commands.orEmpty().filterNot { it.id == id }
        val remaining = commands.map { it.id }.toSet()
        return stored.copy(irProfile = commands.takeIf { it.isNotEmpty() }?.let { stored.irProfile!!.copy(commands = it) },
            allowedIr = stored.allowedIr.intersect(remaining), pairedIrDevices = prune(stored.pairedIrDevices, remaining))
    }

    private fun prune(records: List<IrPairedDevice>, unchanged: Set<String>): List<IrPairedDevice> = records.mapNotNull { record ->
        record.commandIds.intersect(unchanged).takeIf { it.isNotEmpty() }?.let { record.copy(commandIds = it) }
    }
}
