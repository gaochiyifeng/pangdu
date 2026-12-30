package cn.pocket.assistant.home

import org.junit.Assert.*
import org.junit.Test

class IrPairingTest {
    @Test fun offlineCandidateOrderSurvivesAdditionalOnlineEntries() {
        val offline = SmartIrEntry(SmartIrKind.CLIMATE, 1001, "Gree", "Offline")
        val online = SmartIrEntry(SmartIrKind.CLIMATE, 1000, "Gree", "Online")
        assertEquals(listOf(1001, 1000), IrPairingPlanner.brands(listOf(offline, online)).single().entries.map { it.code })
    }
    private fun entry(brand: String = "Gree", code: Int = 1000, kind: SmartIrKind = SmartIrKind.CLIMATE, model: String = "KFR-Test") =
        SmartIrEntry(kind, code, brand, model)

    private fun preset(vararg paths: String, kind: SmartIrKind = SmartIrKind.CLIMATE): SmartIrPreset = SmartIrPreset(
        entry(kind = kind), "Gree", listOf("KFR-Test"), paths.map { SmartIrCommand(it, it, listOf(100, 100)) }, emptyList()
    )

    private fun rejected(block: () -> Unit) {
        try { block(); fail("Expected an invalid pairing selection to be rejected") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun chineseAndEnglishBrandAliasesShareAGroupWithoutMatchingModels() {
        val entries = listOf(entry("Gree", 1000), entry("格力", 1001), entry("Midea", 2000, model = "GREE-格力-1000"))
        val chinese = IrPairingPlanner.brands(entries, "格力").single()
        assertEquals("gree", chinese.id)
        assertEquals(listOf(1000, 1001), chinese.entries.map { it.code })
        assertTrue(chinese.label.contains("格力"))
        assertEquals(chinese, IrPairingPlanner.brands(entries, "gReE").single())
        assertTrue(IrPairingPlanner.brands(entries, "KFR-Test").isEmpty())
        assertTrue(IrPairingPlanner.brands(entries, "1000").isEmpty())
        assertEquals(2, IrPairingPlanner.brands(entries).size)
    }

    @Test fun brandSearchTrimsPunctuationAndMatchesAliasesButNeverModelText() {
        val entries = listOf(entry("Gree", 1000), entry("Midea", 2000, model = "GREE-KFR-格力"))
        assertEquals(1000, IrPairingPlanner.brands(entries, " 格 力 ").single().entries.single().code)
        assertEquals(1000, IrPairingPlanner.brands(entries, "gReE").single().entries.single().code)
        assertTrue(IrPairingPlanner.brands(entries, "KFR").isEmpty())
    }

    @Test fun similarBrandNamesDoNotCollapseIntoAnUnrelatedManufacturer() {
        val entries = listOf(entry("Mitsubishi Electric", 1), entry("Mitsubishi Heavy Industries", 2), entry("Mitsubishi", 3))
        assertEquals(3, IrPairingPlanner.brands(entries, "三菱").size)
        assertEquals(1, IrPairingPlanner.brands(entries, "三菱电机").single().entries.single().code)
        assertEquals(2, IrPairingPlanner.brands(entries, "三菱重工").single().entries.single().code)
    }

    @Test fun brandCandidatesPreserveDifferentCodesAndKindsWithoutAutomaticDeduplicationByWaveform() {
        val entries = listOf(entry(code = 1), entry(code = 2), entry(code = 1, kind = SmartIrKind.MEDIA_PLAYER), entry(code = 1))
        assertEquals(3, IrPairingPlanner.brands(entries).single().entries.size)
        assertEquals("Custom Brand", IrPairingPlanner.brands(listOf(entry("Custom Brand"))).single().label)
    }

    @Test fun climatePrefersCoolAuto26AndDoesNotIncludeUntestedModes() {
        val preset = preset("heat/auto/26", "cool/high/26", "cool/on/26", "auto/auto/26", "cool/auto/25", "cool/auto/26", "off", "on")
        val actions = IrPairingPlanner.actions(preset)
        assertEquals(listOf("on", "cool/auto/26", "off"), actions.map { it.path })
        assertTrue(actions[1].label.contains("26"))
        assertTrue(actions[1].hint.contains("先单独开机"))
        assertEquals(3, actions.size)
    }

    @Test fun climateSelectsNearestTemperatureAndPrefersAutomaticFanOnATie() {
        val candidate = preset("cool/auto/24", "cool/auto/27", "cool/on/25", "auto/auto/26")
        // Equidistant 25/27 candidates prefer automatic fan, then use stable temperature ordering.
        assertEquals("cool/auto/27", IrPairingPlanner.actions(candidate).single().path)
        assertEquals("cool/on/25", IrPairingPlanner.actions(preset("cool/on/25", "cool/auto/29")).single().path)
        assertEquals("auto/on/26.5", IrPairingPlanner.actions(preset("auto/on/26.5")).single().path)
    }

    @Test fun ordinaryFanSpeedsRemainTestableWhenAutomaticIsAbsent() {
        // Midea 1380 publishes low/mid/high only, with complete mode/fan/temperature states.
        val actions = IrPairingPlanner.actions(preset("cool/high/26", "cool/mid/26", "cool/low/26", "off"))
        assertEquals(listOf("cool/low/26", "off"), actions.map { it.path })
        assertTrue(actions.first().hint.contains("低风"))
        assertEquals("cool/medium/26", IrPairingPlanner.actions(preset("cool/medium/26")).single().path)
    }

    @Test fun unknownAmbiguousOrMalformedClimatePathsAreNeverTurnedIntoPowerKeys() {
        val candidate = preset("heat/auto/26", "cool/unknown/26", "cool/auto/off/26", "cool/auto/78", "cool/auto/NaN", "cool/auto/26garbage", "cool~1auto~126", "sources/on", "mystery")
        assertTrue(IrPairingPlanner.actions(candidate).isEmpty())
        assertEquals(listOf("off"), IrPairingPlanner.actions(preset("mystery", "off")).map { it.path })
        assertTrue(IrPairingPlanner.actions(preset("off", "off")).isEmpty())
    }

    @Test fun televisionUsesExplicitPowerPairAndAtMostFourMeaningfulKeys() {
        val raw = preset("sources/on", "on", "off", "power", "volumeUp", "volume_down", "nextChannel", kind = SmartIrKind.MEDIA_PLAYER)
        val candidate = raw.copy(commands = raw.commands.map { if (it.path == "off") it.copy(pattern = listOf(200, 100)) else it })
        val actions = IrPairingPlanner.actions(candidate)
        assertEquals(listOf("on", "off", "volumeUp", "volume_down"), actions.map { it.path })
        assertEquals(4, actions.size)
    }

    @Test fun televisionWithIdenticalOnOffPulsesOffersOneClearlyNamedTest() {
        val candidate = preset("off", "on", "volumeUp", kind = SmartIrKind.MEDIA_PLAYER)
        val actions = IrPairingPlanner.actions(candidate)
        assertEquals(listOf("开关切换", "音量加"), actions.map { it.label })
        val preview = IrPairingPlanner.command(candidate, actions.first(), "客厅电视")
        assertTrue(preview.name.contains("开关切换"))
        assertEquals(candidate.commands.first().pattern, preview.pattern)
        rejected { IrPairingPlanner.profile(candidate, setOf("off"), "客厅电视") }
        assertEquals("power", IrPairingPlanner.actions(preset("on", "off", "power", kind = SmartIrKind.MEDIA_PLAYER)).single().path)
    }

    @Test fun televisionToggleIsClearlyLabelledAndNeverClaimsAnAbsoluteOnState() {
        val candidate = preset("on", "power", "volume_up", "volumeDown", kind = SmartIrKind.MEDIA_PLAYER)
        val actions = IrPairingPlanner.actions(candidate)
        assertEquals(listOf("power", "volume_up", "volumeDown"), actions.map { it.path })
        assertEquals("开关切换", actions.first().label)
        assertTrue(actions.first().hint.contains("再次点击可能会关机"))
        assertTrue(IrPairingPlanner.actions(preset("toggle", "sources/power", "play", kind = SmartIrKind.MEDIA_PLAYER)).isEmpty())
    }

    @Test fun commandValidatesOneCurrentActionAndUsesOnlyACandidateCarrier() {
        val candidate = preset("cool/auto/26", "off")
        val action = IrPairingPlanner.actions(candidate).first()
        val command = IrPairingPlanner.command(candidate, action, "卧室空调")
        assertEquals(38000, command.carrierHz)
        assertEquals(listOf(100, 100), command.pattern)
        assertEquals(SmartIrCatalog.profile(candidate, setOf(action.path), "卧室空调", 38000).commands.single(), command)
        rejected { IrPairingPlanner.command(candidate, action, "") }
        rejected { IrPairingPlanner.command(candidate, action, "卧室空调", 0) }
    }

    @Test fun profileSavesOnlyConfirmedActionsAndDoesNotAuthorizeTheOtherTestKeys() {
        val candidate = preset("on", "cool/auto/26", "off", "heat/auto/26")
        val saved = IrPairingPlanner.profile(candidate, setOf("off"), "卧室空调")
        assertEquals(1, saved.commands.size)
        assertEquals(SmartIrCatalog.profile(candidate, setOf("off"), "卧室空调", 38000), saved)
        rejected { IrPairingPlanner.profile(candidate, emptySet(), "卧室空调") }
        rejected { IrPairingPlanner.profile(candidate, setOf("heat/auto/26"), "卧室空调") }
        rejected { IrPairingPlanner.profile(candidate, setOf("off", "unknown"), "卧室空调") }
    }

    @Test fun commandsRejectUnknownPathsUnselectedSettingsAndInvalidWaveforms() {
        val candidate = preset("cool/auto/25", "cool/auto/26", "off")
        rejected { IrPairingPlanner.command(candidate, IrPairingAction("unknown", "开机", ""), "空调") }
        rejected { IrPairingPlanner.command(candidate, IrPairingAction("cool/auto/25", "开机", ""), "空调") }
        val malformed = candidate.copy(commands = listOf(SmartIrCommand("off", "关机", listOf(-1, 100))))
        rejected { IrPairingPlanner.command(malformed, IrPairingPlanner.actions(malformed).single(), "空调") }
        rejected { IrPairingPlanner.profile(malformed, setOf("off"), "空调") }
    }
}
