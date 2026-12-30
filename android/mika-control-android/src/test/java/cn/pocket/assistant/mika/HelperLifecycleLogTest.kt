package cn.pocket.assistant.mika

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HelperLifecycleLogTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun keepsOnlyTheNewestFiveHundredValidJsonRows() {
        var now = 1_000L
        val file = temporary.newFile(HelperLifecycleLog.FILE_NAME)
        val log = HelperLifecycleLog(
            file = file,
            snapshot = {
                HelperLifecycleLog.Snapshot(
                    adbEnabled = true,
                    wirelessAdbEnabled = false,
                    wifiConnected = false,
                    helperBinderAlive = true,
                )
            },
            clockMillis = { now++ },
        )

        repeat(HelperLifecycleLog.MAX_ROWS + 25) { log.record("event_$it") }

        val rows = file.readLines().filter(String::isNotBlank)
        assertEquals(HelperLifecycleLog.MAX_ROWS, rows.size)
        val parsed = rows.map(::JSONObject)
        assertEquals("event_25", parsed.first().getString("event"))
        assertEquals("event_524", parsed.last().getString("event"))
        parsed.forEach { row ->
            assertTrue(row.getBoolean("adb_enabled"))
            assertFalse(row.getBoolean("adb_wifi_enabled"))
            assertFalse(row.getBoolean("wifi_connected"))
            assertTrue(row.getBoolean("helper_binder_alive"))
            assertTrue(row.getLong("timestamp_ms") >= 1_000L)
        }
    }

    @Test
    fun recentIsBoundedAndPreservesUnknownSystemSettingsAsNull() {
        var event = 0
        val log = HelperLifecycleLog(
            file = temporary.newFile(HelperLifecycleLog.FILE_NAME),
            snapshot = { HelperLifecycleLog.Snapshot(null, null, true, false) },
        )
        repeat(60) { log.record("wifi_${event++}") }

        val recent = log.recent()
        assertEquals(HelperLifecycleLog.DEFAULT_RECENT_ROWS, recent.size)
        assertEquals("wifi_10", JSONObject(recent.first()).getString("event"))
        val last = JSONObject(recent.last())
        assertTrue(last.isNull("adb_enabled"))
        assertTrue(last.isNull("adb_wifi_enabled"))
        assertTrue(last.getBoolean("wifi_connected"))
        assertFalse(last.getBoolean("helper_binder_alive"))
    }
}
