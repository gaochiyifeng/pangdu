package cn.pocket.assistant.home

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HomeStoreJsonTest {
    private val command = IrCommand("paired_key", "卧室空调 · 制冷26", 38_000, listOf(9000, 4500, 560, 560))
    private val record = IrPairedDevice("00000000-0000-0000-0000-000000000001", "卧室空调", "climate", "Gree", 1000,
        setOf(command.id), 1_700_000_000_000L)
    private fun stored() = HomeStored(HomeConnection("https://example.invalid/", "long-token-value"), setOf("climate.bedroom"),
        IrProfile("我的家电", listOf(command)), setOf(command.id), listOf(record))
    private fun rejects(action: () -> Unit) {
        try { action(); fail("must reject") } catch (_: IllegalArgumentException) { }
    }

    @Test fun versionTwoRoundTripPreservesPairingSourceAndPermissions() {
        val original = stored()
        val json = HomeStoreJson.encode(original)
        assertEquals(2, json.getInt("version"))
        assertEquals(original, HomeStoreJson.decode(JSONObject(json.toString())))
    }

    @Test fun oldPayloadWithoutVersionOrPairingsKeepsPreviousPermissions() {
        val json = HomeStoreJson.encode(stored()).apply { remove("version"); remove("paired_ir_devices") }
        val loaded = HomeStoreJson.decode(JSONObject(json.toString()))
        assertEquals(stored().copy(pairedIrDevices = emptyList()), loaded)
        assertEquals(2, HomeStoreJson.encode(loaded).getInt("version"))
    }

    @Test fun emptyLegacyPayloadDoesNotCreatePairingsOrAuthorization() {
        val loaded = HomeStoreJson.decode(JSONObject())
        assertEquals(HomeStored(), loaded)
    }

    @Test fun legacyOrphanAuthorizationIsPruned() {
        val json = HomeStoreJson.encode(stored()).apply { remove("paired_ir_devices"); put("allowed_ir", JSONArray(listOf(command.id, "missing"))) }
        assertEquals(setOf(command.id), HomeStoreJson.decode(json).allowedIr)
    }

    @Test fun unapprovedPairingRemainsUnapprovedAfterRestart() {
        val original = stored().copy(allowedIr = emptySet())
        assertEquals(original, HomeStoreJson.decode(JSONObject(HomeStoreJson.encode(original).toString())))
    }

    @Test fun duplicateDeviceIdsAreRejected() {
        val json = HomeStoreJson.encode(stored())
        json.getJSONArray("paired_ir_devices").put(JSONObject(json.getJSONArray("paired_ir_devices").getJSONObject(0).toString()))
        rejects { HomeStoreJson.decode(json) }
    }

    @Test fun commandCannotBelongToTwoDevicesOnDisk() {
        val json = HomeStoreJson.encode(stored())
        val other = JSONObject(json.getJSONArray("paired_ir_devices").getJSONObject(0).toString())
            .put("id", "00000000-0000-0000-0000-000000000002")
        json.getJSONArray("paired_ir_devices").put(other)
        rejects { HomeStoreJson.decode(json) }
    }

    @Test fun orphanConfirmedCommandRejectsMetadataRatherThanGrantingIt() {
        val json = HomeStoreJson.encode(stored())
        json.getJSONArray("paired_ir_devices").getJSONObject(0).put("command_ids", JSONArray(listOf("missing")))
        rejects { HomeStoreJson.decode(json) }
    }

    @Test fun duplicateCommandIdsAndFractionalMetadataAreRejected() {
        val duplicate = HomeStoreJson.encode(stored())
        duplicate.getJSONArray("paired_ir_devices").getJSONObject(0).put("command_ids", JSONArray(listOf(command.id, command.id)))
        rejects { HomeStoreJson.decode(duplicate) }
        val fractional = HomeStoreJson.encode(stored())
        fractional.getJSONArray("paired_ir_devices").getJSONObject(0).put("confirmed_at", 100.5)
        rejects { HomeStoreJson.decode(fractional) }
    }

    @Test fun invalidProvenanceAndFuturePayloadVersionAreRejected() {
        val json = HomeStoreJson.encode(stored())
        json.getJSONArray("paired_ir_devices").getJSONObject(0).put("kind", "script")
        rejects { HomeStoreJson.decode(json) }
        rejects { HomeStoreJson.decode(HomeStoreJson.encode(stored()).put("version", 3)) }
    }

    @Test fun encodeCannotPersistAnAuthorizationToAMissingCommand() {
        rejects { HomeStoreJson.encode(stored().copy(allowedIr = setOf("missing"))) }
    }

    @Test fun encodeCannotPersistBrokenPairingReferences() {
        rejects { HomeStoreJson.encode(stored().copy(irProfile = null, allowedIr = emptySet())) }
    }
}
