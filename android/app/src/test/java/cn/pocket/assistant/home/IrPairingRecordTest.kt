package cn.pocket.assistant.home

import org.junit.Assert.*
import org.junit.Test

class IrPairingRecordTest {
    private val firstId = "00000000-0000-0000-0000-000000000001"
    private val secondId = "00000000-0000-0000-0000-000000000002"
    private fun command(id: String, pulse: Int = 9000) = IrCommand(id, id, 38_000, listOf(pulse, 4500, 560, 560))
    private fun profile(vararg commands: IrCommand) = IrProfile("卧室空调", commands.toList())
    private fun record(vararg ids: String, deviceId: String = firstId) = IrPairedDevice(
        deviceId, "卧室空调", "climate", "Gree", 1000, ids.toSet(), 1_700_000_000_000L)
    private fun saved(vararg commands: IrCommand, allow: Boolean = true): HomeStored =
        IrPairingRecords.save(HomeStored(), profile(*commands), record(*commands.map { it.id }.toTypedArray()), allow)
    private fun rejects(action: () -> Unit) {
        try { action(); fail("must reject") } catch (_: IllegalArgumentException) { }
    }

    @Test fun mergeKeepsOtherDevicesAndUnapprovedLegacyCommands() {
        val old = command("old"); val unapproved = command("private")
        val baseline = HomeStored(HomeConnection("https://example.invalid/", "long-token-value"), setOf("climate.old"),
            profile(old, unapproved), setOf("old"))
        val incoming = command("paired")
        val result = IrPairingRecords.save(baseline, profile(incoming), record("paired"), true)
        assertEquals(baseline.connection, result.connection)
        assertEquals(baseline.allowedEntities, result.allowedEntities)
        assertEquals(listOf(old, unapproved, incoming), result.irProfile!!.commands)
        assertEquals(setOf("old", "paired"), result.allowedIr)
        assertEquals(listOf(record("paired")), result.pairedIrDevices)
        assertEquals(setOf("old"), baseline.allowedIr)
    }

    @Test fun saveWithoutAiPermissionDoesNotAuthorizeTheNewKeys() {
        val result = IrPairingRecords.save(HomeStored(), profile(command("paired")), record("paired"), false)
        assertTrue(result.allowedIr.isEmpty())
        assertEquals(setOf("paired"), result.pairedIrDevices.single().commandIds)
    }

    @Test fun pairingRecordMustExactlyMatchConfirmedProfile() {
        rejects { IrPairingRecords.save(HomeStored(), profile(command("one")), record("one", "unconfirmed"), true) }
        rejects { IrPairingRecords.save(HomeStored(), profile(command("one"), command("two")), record("one"), true) }
    }

    @Test fun sameIdLegacyCommandCannotBeAdoptedEvenWhenIdentical() {
        val command = command("one")
        val existing = HomeStored(irProfile = profile(command))
        rejects { IrPairingRecords.save(existing, profile(command), record("one"), true) }
        assertTrue(existing.allowedIr.isEmpty())
        assertTrue(existing.pairedIrDevices.isEmpty())
    }

    @Test fun otherDeviceCommandCannotBeOverwrittenOrShared() {
        val existing = saved(command("one"))
        rejects { IrPairingRecords.save(existing, profile(command("one")), record("one", deviceId = secondId), true) }
        rejects { IrPairingRecords.save(existing, profile(command("one", 8000)), record("one", deviceId = secondId), true) }
        assertEquals(9000, existing.irProfile!!.commands.single().pattern.first())
    }

    @Test fun equalNamesCanCoexistWithDifferentCommandAndDeviceIds() {
        val result = IrPairingRecords.save(saved(command("first")), profile(command("second")), record("second", deviceId = secondId), false)
        assertEquals(2, result.pairedIrDevices.size)
        assertEquals(1, result.pairedIrDevices.map { it.name }.toSet().size)
        assertEquals(setOf("first"), result.allowedIr)
    }

    @Test fun duplicateDeviceIdCannotChangeItsConfirmedContents() {
        val existing = saved(command("one"))
        rejects { IrPairingRecords.save(existing, profile(command("two")), record("two"), true) }
        rejects { IrPairingRecords.save(existing, profile(command("one", 8000)), record("one"), true) }
        rejects { IrPairingRecords.save(existing, profile(command("one")), record("one").copy(code = 1001), true) }
    }

    @Test fun identicalSaveIsIdempotentAndOnlyChangesItsOwnAuthorization() {
        val existing = saved(command("one"))
        val disabled = IrPairingRecords.save(existing, profile(command("one")), record("one"), false)
        assertEquals(1, disabled.pairedIrDevices.size)
        assertEquals(existing.irProfile, disabled.irProfile)
        assertTrue(disabled.allowedIr.isEmpty())
        assertEquals(existing, IrPairingRecords.save(disabled, profile(command("one")), record("one"), true))
    }

    @Test fun pairingRejectsInvalidPulseOrFrequencyBeforeChangingState() {
        rejects { IrPairingRecords.save(HomeStored(), profile(command("one").copy(carrierHz = 9999)), record("one"), true) }
        rejects { IrPairingRecords.save(HomeStored(), profile(command("one").copy(pattern = listOf(0, 500))), record("one"), true) }
    }

    @Test fun pairingRejectsInvalidRecordFields() {
        val valid = record("one")
        listOf(valid.copy(id = "not-a-uuid"), valid.copy(kind = "any_script"), valid.copy(brand = ""),
            valid.copy(name = "\n"), valid.copy(code = 0), valid.copy(code = 1_000_000),
            valid.copy(confirmedAt = 0), valid.copy(commandIds = emptySet()), valid.copy(commandIds = setOf("UPPER")))
            .forEach { invalid -> rejects { IrPairingRecords.validate(invalid) } }
    }

    @Test fun appendImportChangesRevokeAuthorizationAndOldConfirmation() {
        val existing = saved(command("one"), command("two"))
        val result = IrPairingRecords.mergeImport(existing, profile(command("one", 8000), command("new")), true)
        assertEquals(setOf("two"), result.allowedIr)
        assertEquals(setOf("two"), result.pairedIrDevices.single().commandIds)
        assertEquals(3, result.irProfile!!.commands.size)
        assertEquals(8000, result.irProfile!!.commands.first { it.id == "one" }.pattern.first())
    }

    @Test fun changingOnlyCommandLabelAlsoClearsOldConfirmation() {
        val existing = saved(command("one"))
        val result = IrPairingRecords.mergeImport(existing, profile(command("one").copy(name = "另一个设备")), true)
        assertTrue(result.allowedIr.isEmpty())
        assertTrue(result.pairedIrDevices.isEmpty())
    }

    @Test fun unchangedAppendImportPreservesConfirmedKeysWithoutGrantingNewOnes() {
        val existing = saved(command("one"))
        val result = IrPairingRecords.mergeImport(existing, profile(command("one"), command("two")), true)
        assertEquals(existing.pairedIrDevices, result.pairedIrDevices)
        assertEquals(setOf("one"), result.allowedIr)
    }

    @Test fun replacementImportAlwaysClearsPairingAndAuthorization() {
        val existing = saved(command("one"))
        val result = IrPairingRecords.mergeImport(existing, profile(command("one")), false)
        assertTrue(result.allowedIr.isEmpty())
        assertTrue(result.pairedIrDevices.isEmpty())
    }

    @Test fun removingOneCommandPrunesOnlyThatConfirmation() {
        val existing = saved(command("one"), command("two"))
        val result = IrPairingRecords.removeCommand(existing, "one")
        assertEquals(setOf("two"), result.allowedIr)
        assertEquals(setOf("two"), result.pairedIrDevices.single().commandIds)
        assertEquals(listOf(command("two")), result.irProfile!!.commands)
    }

    @Test fun removingLastCommandRemovesEmptyPairing() {
        val result = IrPairingRecords.removeCommand(saved(command("one")), "one")
        assertNull(result.irProfile)
        assertTrue(result.allowedIr.isEmpty())
        assertTrue(result.pairedIrDevices.isEmpty())
    }

    @Test fun devicePermissionChangesAffectOnlyItsConfirmedKeys() {
        val other = IrPairingRecords.save(saved(command("one")), profile(command("two")), record("two", deviceId = secondId), true)
        val disabled = IrPairingRecords.authorize(other, firstId, false)
        assertEquals(setOf("two"), disabled.allowedIr)
        assertEquals(other.pairedIrDevices, disabled.pairedIrDevices)
        assertEquals(setOf("one", "two"), IrPairingRecords.authorize(disabled, firstId, true).allowedIr)
    }

    @Test fun authorizationCannotRestoreAKeyWhoseContentChangedAfterPairing() {
        val changed = IrPairingRecords.mergeImport(saved(command("one"), command("two")), profile(command("one", 8000)), true)
        val enabled = IrPairingRecords.authorize(changed, firstId, true)
        assertEquals(setOf("two"), enabled.allowedIr)
        assertFalse("one" in enabled.pairedIrDevices.single().commandIds)
    }

    @Test fun removedDeviceCannotBeAuthorizedAgain() {
        val result = IrPairingRecords.remove(saved(command("one")), firstId)
        rejects { IrPairingRecords.authorize(result, firstId, true) }
        assertNull(result.irProfile)
    }

    @Test fun removingDeviceKeepsOtherDeviceAndLegacyUnapprovedCommand() {
        val two = IrPairingRecords.save(saved(command("one")), profile(command("two")), record("two", deviceId = secondId), false)
        val baseline = IrPairingRecords.mergeImport(two, profile(command("legacy")), true)
        val result = IrPairingRecords.remove(baseline, firstId)
        assertEquals(setOf("two", "legacy"), result.irProfile!!.commands.map { it.id }.toSet())
        assertEquals(secondId, result.pairedIrDevices.single().id)
        assertTrue(result.allowedIr.isEmpty())
    }

    @Test fun profileLimitCannotDropEarlierDevicesToMakeRoom() {
        val existing = HomeStored(irProfile = profile(*(1..100).map { command("old_$it") }.toTypedArray()))
        rejects { IrPairingRecords.save(existing, profile(command("new")), record("new"), true) }
        assertEquals(100, existing.irProfile!!.commands.size)
    }
}
