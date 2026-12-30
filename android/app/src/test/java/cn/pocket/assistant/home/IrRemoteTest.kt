package cn.pocket.assistant.home

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class IrRemoteTest {
    private fun command(path: String, value: Int = 560) = SmartIrCommand(path, path, listOf(9000, 4500, value, 560))
    private fun profile() = IrRemoteProfile("climate", 1380, "Midea", listOf("Test"), "C", listOf(
        command("off"), command("cool/low/23", 561), command("cool/low/24", 562), command("cool/high/24", 563),
        command("heat/low/24", 564), command("cool/low/on/24", 565)), emptyList())
    private fun device(profile: IrRemoteProfile = profile()) = IrRemoteDevice("00000000-0000-0000-0000-000000000009", "客厅空调", "客厅", listOf("大空调"),
        "climate", "Midea", 1380, IrRemoteProfile.hash(profile.json().toString()), 38000, setOf("off", "cool/low/23"), true,
        IrRemoteState(true, "cool", "low", 23.0))
    private fun rejects(block: () -> Unit) { try { block(); fail("must reject") } catch (_: IllegalArgumentException) {} catch (_: IllegalStateException) {} }

    @Test fun preciseTemperatureChangeSelectsExistingWaveform() {
        val p = profile(); val plan = p.plan(device(), JSONObject().put("temperature", 24))
        assertEquals("cool/low/24", plan.command?.path)
        assertEquals(562, plan.command!!.pattern[2])
        assertEquals(24.0, plan.state.temperature)
    }
    @Test fun manualAndVoiceChangesUseTheLatestPersistedCombinationInBothDirections() {
        val p = profile()
        fun reload(d: IrRemoteDevice) = IrRemoteDevice.parse(JSONObject(d.json().toString()))
        val d = device(p).copy(defaultState = IrRemoteState(true, "heat", "low", 24.0))
        val first = p.plan(d, JSONObject().put("command", "cool/low/23"))
        val sent23 = reload(d.afterEmission(first.state, true, 100))
        val second = p.plan(sent23, JSONObject().put("temperature", 24))
        assertEquals("cool/low/24", second.command!!.path)
        assertNotEquals(first.command!!.pattern, second.command!!.pattern)
        val sent24 = reload(sent23.afterEmission(second.state, true, 101))
        assertEquals(second.state, p.panelState(sent24))
        assertEquals(first.command, p.plan(sent24, JSONObject().put("temperature", 23)).command)
        val lost = reload(sent24.afterEmission(first.state, false, 102))
        assertEquals("unknown", lost.stateSource)
        assertEquals(0L, lost.lastSentAt)
        assertNull(lost.lastSentState)
        assertEquals(d.defaultState, p.panelState(lost))
    }
    @Test fun explicitPanelPathDoesNotReuseAnOldSwingOrBypassNoWake() {
        val p = profile()
        val off = device(p).copy(stateSource = "last_sent", lastSentAt = 10, temperatureTurnsOn = false,
            lastSentState = IrRemoteState(false, "cool", "low", 24.0, "on"))
        val panel = p.plan(off, JSONObject().put("command", "cool/low/23"))
        assertTrue(panel.savedOnly)
        assertNull(panel.command)
        assertNull(panel.state.swing)
        val saved23 = IrRemoteDevice.parse(off.saveForNextStart(panel.state).json())
        val voice = p.plan(saved23, JSONObject().put("temperature", 24))
        assertTrue(voice.savedOnly)
        val saved24 = IrRemoteDevice.parse(saved23.saveForNextStart(voice.state).json())
        val status = saved24.describeState(JSONObject())
        assertTrue(status.isNull("last_sent_state"))
        assertTrue(status.isNull("last_sent_at"))
        assertEquals(24, status.getJSONObject("saved_state").getInt("temperature"))
        assertEquals("cool/low/24", p.plan(saved24, JSONObject().put("power", true)).command?.path)
        assertEquals("cool/low/23", p.plan(off.copy(temperatureTurnsOn = true), JSONObject().put("command", "cool/low/23")).command?.path)
    }
    @Test fun unsupportedTemperatureDoesNotRoundOrSendAdjacentCode() {
        rejects { profile().plan(device(), JSONObject().put("temperature", 25)) }
        rejects { profile().plan(device(), JSONObject().put("temperature", 23.5)) }
    }
    @Test fun requestedModeAndFanMustExistAsExactCombination() {
        assertEquals("cool/high/24", profile().plan(device(), JSONObject().put("temperature", 24).put("fan", "high")).command?.path)
        rejects { profile().plan(device(), JSONObject().put("temperature", 23).put("fan", "high")) }
        assertEquals("heat/low/24", profile().plan(device(), JSONObject().put("temperature", 24).put("mode", "heat")).command?.path)
    }
    @Test fun swingIsPartOfExactCombinationRatherThanIndependentGuess() {
        assertEquals("cool/low/on/24", profile().plan(device(), JSONObject().put("temperature", 24).put("swing", "on")).command?.path)
        rejects { profile().plan(device(), JSONObject().put("swing", "on")) }
    }
    @Test fun offOnlyConfirmationCannotMatchAnEntireAc() {
        assertFalse(profile().matchingReady(setOf("off")))
        assertFalse(profile().matchingReady(setOf("cool/low/23")))
        assertTrue(profile().matchingReady(setOf("off", "cool/low/23")))
    }
    @Test fun fullProfileRetainsCommandsOutsideSamples() {
        val p = profile(); val loaded = IrRemoteProfile.parse(p.json().toString())
        assertEquals(p, loaded)
        assertEquals(6, loaded.commands.size)
        assertEquals(5, loaded.states.size)
    }
    @Test fun unknownOrFractionalPulseIsRejected() {
        val p = profile().json()
        p.getJSONArray("commands").getJSONObject(0).getJSONArray("pattern").put(0, 0.5)
        rejects { IrRemoteProfile.parse(p.toString()) }
    }
    @Test fun duplicatePathsRejectedBeforePairing() {
        val p = profile(); rejects { IrRemoteProfile.parse(p.copy(commands = p.commands + p.commands.first()).json().toString()) }
    }
    @Test fun metadataRoundTripKeepsScopedPermissionAndSource() {
        val d = device().copy(allowed = false, lastSentState = IrRemoteState(false, "cool", "low", 24.0), lastSentAt = 42, stateSource = "last_sent")
        assertEquals(d, IrRemoteDevice.parse(d.json()))
        val stored = HomeStored(remoteDevices = listOf(d))
        assertEquals(stored, HomeStoreJson.decode(HomeStoreJson.encode(stored)))
    }
    @Test fun twoDevicesWithSamePresetKeepDistinctIdentityAndGrant() {
        val a = device(); val b = a.copy(id = "00000000-0000-0000-0000-000000000010", name = "卧室", allowed = false)
        val stored = HomeStored(remoteDevices = listOf(a, b))
        assertEquals(listOf(true, false), HomeStoreJson.decode(HomeStoreJson.encode(stored)).remoteDevices.map { it.allowed })
    }
    @Test fun stateFromOtherRemoteIsNeverMerged() {
        val p = profile(); val a = device().copy(lastSentState = IrRemoteState(true, "heat", "low", 24.0), stateSource = "last_sent")
        assertEquals("heat/low/24", p.plan(a, JSONObject().put("power", true)).command?.path)
        assertEquals("cool/low/23", p.plan(device(), JSONObject().put("power", true)).command?.path)
    }
    @Test fun controlPanelFollowsPersistedManualOrAiStateWithoutClaimingDeviceReadback() {
        val p = profile()
        val baseline = device(p)
        val sent = baseline.copy(lastSentState = IrRemoteState(true, "heat", "low", 24.0), stateSource = "last_sent")
        assertEquals(sent.lastSentState, p.panelState(sent))
        val manuallyOff = sent.copy(lastSentState = IrRemoteState(false, "cool", "low", 24.0), lastSentAt = 12, stateSource = "last_sent")
        assertEquals(manuallyOff.lastSentState, p.panelState(manuallyOff))
        val unknown = manuallyOff.copy(stateSource = "unknown")
        assertEquals(baseline.defaultState, p.panelState(unknown))
    }
    @Test fun offTemperaturePreferenceCanSaveWithoutEmission() {
        val d = device().copy(lastSentState = IrRemoteState(false, "cool", "low", 23.0), stateSource = "last_sent", temperatureTurnsOn = false)
        val plan = profile().plan(d, JSONObject().put("temperature", 24))
        assertTrue(plan.savedOnly); assertNull(plan.command); assertEquals(false, plan.state.power)
        assertNotNull(profile().plan(d, JSONObject().put("temperature", 24).put("power", true)).command)
    }
    @Test fun toggleDoesNotPretendAbsolutePowerControl() {
        val p = IrRemoteProfile("media_player", 1000, "TV", listOf("Test"), "C", listOf(command("power"), command("volumeUp")), emptyList())
        val d = device(p).copy(kind = "media_player", defaultState = IrRemoteState())
        rejects { p.plan(d, JSONObject().put("power", false)) }
        rejects { p.plan(d, JSONObject().put("power", true)) }
        assertNull(p.plan(d, JSONObject().put("command", "power")).state.power)
    }
    @Test fun sharedTvWaveformKeepsRawSnapshotButOnlyPublishesExplicitToggle() {
        val raw = IrRemoteProfile("media_player", 1020, "TV", emptyList(), "C", listOf(
            command("POWER_ON"), command("powerOff"), command("volumeUp", 561), command("sources/on", 562)), emptyList())
        val p = IrRemoteProfile.parse(raw.json().toString())
        val d = device(p).copy(kind = p.kind, defaultState = IrRemoteState())
        assertEquals(raw.commands, p.commands)
        assertTrue(p.matchingReady(setOf("powerOff")))
        assertEquals(listOf("power_toggle", "volumeUp", "sources/on"), p.actions().map { it.path })
        assertNull(p.direct(setOf("power_on", "poweroff")))
        assertEquals(3, p.capabilities().getInt("commands_total"))
        for (key in listOf("POWER_ON", "powerOff")) rejects { p.plan(d, JSONObject().put("command", key)) }
        for (power in listOf(true, false)) rejects { p.plan(d, JSONObject().put("power", power)) }
        val toggle = p.plan(d, JSONObject().put("command", "power_toggle"))
        assertEquals(raw.commands.first().pattern, toggle.command!!.pattern)
        assertNull(toggle.state.power)
        assertEquals(561, p.plan(d, JSONObject().put("command", "volumeUp")).command!!.pattern[2])
        assertNull(p.plan(d, JSONObject().put("command", "sources/on")).state.power)
        val explicit = raw.copy(commands = raw.commands + command("power"))
        assertEquals(listOf("volumeUp", "sources/on", "power"), explicit.actions().map { it.path })
    }
    @Test fun distinctTvWaveformsStillAllowAbsolutePower() {
        val p = IrRemoteProfile("media_player", 1000, "TV", emptyList(), "C", listOf(command("on"), command("off", 561)), emptyList())
        val d = device(p).copy(kind = p.kind, defaultState = IrRemoteState())
        assertEquals("on", p.plan(d, JSONObject().put("power", true)).command?.path)
        assertEquals("off", p.plan(d, JSONObject().put("power", false)).command?.path)
    }
    @Test fun arbitraryOrMixedFieldsNeverGenerateSignals() {
        rejects { profile().plan(device(), JSONObject().put("script", "bad")) }
        rejects { profile().plan(device(), JSONObject().put("command", "off").put("power", true)) }
        rejects { profile().plan(device(), JSONObject().put("power", false).put("temperature", 24)) }
        rejects { profile().plan(device(), JSONObject().put("temperature", "24")) }
    }
    @Test fun unknownPreviousStateFallsBackToExplicitSavedDefault() {
        val d = device().copy(lastSentState = IrRemoteState(true, "heat", "low", 24.0), stateSource = "unknown")
        assertEquals("cool/low/23", profile().plan(d, JSONObject().put("power", true)).command?.path)
    }
    @Test fun snapshotHashChangesWhenAnyWaveformChanges() {
        val p = profile(); val changed = p.copy(commands = p.commands.drop(1) + command("off", 777))
        assertNotEquals(IrRemoteProfile.hash(p.json().toString()), IrRemoteProfile.hash(changed.json().toString()))
    }
}
