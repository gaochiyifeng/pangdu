package cn.pocket.assistant.home

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.core.ToolCall
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Packaged SmartIR data and real encrypted persistence. No calls to the IR transmitter. */
@RunWith(AndroidJUnit4::class)
class CompleteRemoteInstrumentedTest {
    private fun isolated(): Pair<Context, File> {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(base.cacheDir, "complete-remote-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? {
                check(name != Context.CONSUMER_IR_SERVICE) { "Tests must never acquire an IR transmitter" }
                return super.getSystemService(name)
            }
            override fun getNoBackupFilesDir(): File = File(dir, "no-backup").apply { mkdirs() }
            override fun getFilesDir(): File = File(dir, "files").apply { mkdirs() }
        }
        return context to dir
    }
    private fun preset(context: Context): SmartIrPreset {
        val text = context.assets.open("ir-catalog/codes/climate/1380.json").bufferedReader().use { it.readText() }
        return SmartIrCatalog.parsePreset(SmartIrEntry(SmartIrKind.CLIMATE, 1380, "Midea", "Unknown"), text)
    }

    @Test fun fullMideaRemoteOverHundredCommandsSurvivesRestartAndCompiles23And24(): Unit = runBlocking {
        val (context, dir) = isolated()
        try {
            val p = preset(context)
            assertTrue(p.commands.size > 100)
            val home = HomeTools(context)
            val device = home.saveRemote(p, setOf("off", "cool/low/23"), "客厅空调", true)
            val restarted = HomeTools(context)
            val saved = restarted.state.value.remoteDevices.single()
            assertEquals(device, saved)
            assertEquals(p.commands.size, restarted.remoteProfile(saved.id).commands.size)
            val profile = restarted.remoteProfile(saved.id)
            val fromManual = profile.plan(saved, JSONObject().put("mode", "cool").put("fan", "low").put("temperature", 23).put("power", true))
            val fromVoice = profile.plan(saved.copy(lastSentState = fromManual.state, stateSource = "last_sent"), JSONObject().put("temperature", 24))
            assertEquals("cool/low/23", fromManual.command?.path)
            assertEquals("cool/low/24", fromVoice.command?.path)
            assertNotEquals(fromManual.command?.pattern, fromVoice.command?.pattern)
            val listed = JSONObject(restarted.execute(ToolCall("test", "home_list_devices", "{}")))
            assertEquals("native_ir", listed.getJSONArray("devices").getJSONObject(0).getString("route"))
            assertFalse(listed.toString().contains("请先在家电设置中连接 Home Assistant"))
        } finally { dir.deleteRecursively() }
    }

    @Test fun revocationBlocksAiBeforeAnyEmitterAttemptAndKeepsManualProfile(): Unit = runBlocking {
        val (context, dir) = isolated()
        try {
            val home = HomeTools(context)
            val device = home.saveRemote(preset(context), setOf("off", "cool/low/23"), "卧室空调", false)
            val refused = JSONObject(home.execute(ToolCall("test", "home_control_remote", JSONObject().put("device_id", device.id).put("state", JSONObject().put("power", true)).toString())))
            assertEquals("HOME_DEVICE_NOT_AUTHORIZED", refused.getString("code"))
            assertFalse(refused.getBoolean("ok"))
            assertTrue(home.remoteProfile(device.id).states.any { it.state.temperature == 24.0 })
            home.authorizeRemote(device.id, true)
            val caps = JSONObject(home.execute(ToolCall("test", "home_remote_capabilities", JSONObject().put("device_id", device.id).toString())))
            assertTrue(caps.getJSONArray("combinations").length() > 100)
            home.authorizeRemote(device.id, false)
            val restarted = HomeTools(context)
            assertFalse(restarted.state.value.remoteDevices.single().allowed)
        } finally { dir.deleteRecursively() }
    }

    @Test fun oldSingleOffUpgradeKeepsOriginalWaveformAndRequiresNewGrant(): Unit = runBlocking {
        val (context, dir) = isolated()
        try {
            val p = preset(context)
            val oldProfile = SmartIrCatalog.profile(p, setOf("off"), "客厅", 38000)
            val oldId = UUID.randomUUID().toString()
            val old = IrPairedDevice(oldId, "客厅", "climate", "Midea", 1380, oldProfile.commands.map { it.id }.toSet(), System.currentTimeMillis())
            val home = HomeTools(context)
            home.savePairedIr(oldProfile, old, true)
            try { home.saveRemote(p, setOf("off"), "客厅", true, oldId); fail("off alone cannot validate AC") } catch (_: IllegalArgumentException) {}
            home.saveRemote(p, setOf("off", "cool/low/23"), "客厅", false, oldId)
            val state = HomeTools(context).state.value
            assertEquals(old, state.pairedIrDevices.single())
            assertEquals(oldProfile.commands.single(), state.irProfile!!.commands.single())
            assertFalse(state.remoteDevices.single().allowed)
            assertTrue(state.allowedIr.isEmpty())
        } finally { dir.deleteRecursively() }
    }

    @Test fun savedOnlyPanelThenVoiceUpdatesPersistWithoutAcquiringAnEmitter(): Unit = runBlocking {
        val (context, dir) = isolated()
        try {
            val home = HomeTools(context)
            val device = home.saveRemote(preset(context), setOf("off", "cool/low/23"), "空调", true)
            home.configureRemote(device.id, "", emptyList(), temperatureTurnsOn = false)
            home.synchronizeRemoteState(device.id, IrRemoteState(false, "cool", "low", 23.0))
            val synced = JSONObject(home.execute(ToolCall("test", "home_list_devices", "{}"))).getJSONArray("devices").getJSONObject(0)
            assertTrue(synced.isNull("last_sent_state"))
            assertFalse(synced.getJSONObject("user_synced_state").getBoolean("power"))
            val manual = home.controlRemote(device.id, JSONObject().put("command", "cool/low/23"), requireAi = false)
            assertTrue(manual.getBoolean("saved_only"))
            val args = JSONObject().put("device_id", device.id).put("state", JSONObject().put("temperature", 24))
            val voice = JSONObject(home.execute(ToolCall("test", "home_control_remote", args.toString())))
            assertEquals("SAVED_ONLY", voice.getString("code"))
            assertFalse(voice.getBoolean("signal_sent"))
            assertFalse(voice.getBoolean("physical_confirmation"))
            val restarted = HomeTools(context)
            val saved = restarted.state.value.remoteDevices.single()
            assertEquals("saved_only", saved.stateSource)
            val plan = restarted.remoteProfile(saved.id).plan(saved, JSONObject().put("power", true))
            assertEquals("cool/low/24", plan.command?.path)
        } finally { dir.deleteRecursively() }
    }

    @Test fun packagedSonyTvKeepsPreviousConfirmationsAndOffersOnlyOnePowerToggle(): Unit = runBlocking {
        val (context, dir) = isolated()
        try {
            val text = context.assets.open("ir-catalog/codes/media_player/1020.json").bufferedReader().use { it.readText() }
            val tv = SmartIrCatalog.parsePreset(SmartIrEntry(SmartIrKind.MEDIA_PLAYER, 1020, "Sony", "Unknown"), text)
            assertEquals("开关切换", IrPairingPlanner.actions(tv).first().label)
            val saved = HomeTools(context).saveRemote(tv, setOf("off"), "客厅电视", true)
            val profile = HomeTools(context).remoteProfile(saved.id)
            assertTrue(profile.matchingReady(saved.confirmedPaths))
            assertFalse(profile.actions().any { it.path == "on" || it.path == "off" })
            val toggle = profile.plan(saved, JSONObject().put("command", "power_toggle"))
            assertEquals(tv.commands.single { it.path == "off" }.pattern, toggle.command!!.pattern)
            assertNull(toggle.state.power)
            assertEquals("volumeUp", profile.plan(saved, JSONObject().put("command", "volumeUp")).command?.path)
        } finally { dir.deleteRecursively() }
    }

    @Test fun explicitUserStateSyncPersistsWithoutSendingSignal(): Unit = runBlocking {
        val (context, dir) = isolated()
        try {
            val home = HomeTools(context)
            val device = home.saveRemote(preset(context), setOf("off", "cool/low/23"), "空调", true)
            home.synchronizeRemoteState(device.id, IrRemoteState(true, "cool", "low", 24.0))
            val loaded = HomeTools(context).state.value.remoteDevices.single()
            assertEquals("user_synced", loaded.stateSource)
            assertEquals(24.0, loaded.lastSentState!!.temperature)
            home.forgetRemoteState(device.id)
            assertEquals("unknown", HomeTools(context).state.value.remoteDevices.single().stateSource)
        } finally { dir.deleteRecursively() }
    }
}
