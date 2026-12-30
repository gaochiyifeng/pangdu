package cn.pocket.assistant.pc

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class AgentHistoryTest {
    private val disk = mutableMapOf<String, String>()
    private fun store() = AgentHistory({ disk[it] }) { pc, value ->
        if (value == null) disk.remove(pc) else disk[pc] = value
    }

    @Test fun recordedMetadataExcludesDirectoriesAndRemoteDetails() {
        val h = store()
        val visit = h.record("device", AgentSpec.CODEX, false, "D:\\Private\\draft").single()
        assertEquals("D:\\Private\\draft", h.recent("device").single().directory)
        val item = JSONArray(disk.getValue("device")).getJSONObject(0)
        assertEquals(setOf("id","agent","hosted","at","slot"), item.keys().asSequence().toSet())
        assertEquals(1, item.get("slot"))
        assertEquals(visit.copy(directory = ""), store().recent("device").single())
    }

    @Test fun devicesAreIsolatedIncludingRemovalAndClearing() {
        val h = store()
        val a = h.record("pc1", AgentSpec.CLAUDE, true, "/a").single()
        val b = h.record("pc2", AgentSpec.CLAUDE, true, "/b").single()
        assertEquals(listOf(a), h.remove("pc1", b.id))
        h.clear("pc1")
        assertFalse(disk.containsKey("pc1"))
        assertEquals(listOf(b), h.recent("pc2"))
        assertTrue(h.remove("pc2", b.id).isEmpty())
    }

    @Test fun separateAttachmentsRetainOnlyMostRecentTwenty() {
        val h = store()
        repeat(24) { h.record("pc", AgentSpec.GEMINI, it % 2 == 0, "/dir/" + it) }
        val items = h.recent("pc")
        assertEquals(20, items.map { it.id }.distinct().size)
        assertEquals("/dir/23", items.first().directory)
        assertEquals("/dir/4", items.last().directory)
        assertFalse(items.first().hosted)
        assertTrue(items.last().hosted)
    }

    @Test fun malformedOrUnknownEntriesDoNotOverrideValidHistory() {
        val h = store()
        disk["pc"] = "invalid"
        assertTrue(h.recent("pc").isEmpty())
        val entry = h.record("pc", AgentSpec.CLAUDE, true, "/dir").single()
        val array = JSONArray(disk.getValue("pc"))
        array.put(org.json.JSONObject(array.getJSONObject(0).toString()).put("agent", "unknown"))
        array.put("bad")
        disk["pc"] = array.toString()
        assertEquals(listOf(entry), h.recent("pc"))
    }

    @Test fun onlyMissingSlotDefaultsToOneAndInvalidRowsNeverBecomeShortcuts() {
        val h = store()
        val first = h.record("pc", AgentSpec.CODEX, true, "D:/private", "a".repeat(32)).single()
        val row = JSONArray(disk.getValue("pc")).getJSONObject(0)
        row.remove("slot")
        disk["pc"] = JSONArray().put(row).toString()
        assertEquals(first, h.recent("pc").single())
        for (bad in listOf("null", "false", "0", "3", "2.0", "\"2\"")) {
            disk["pc"] = "[${row.toString().dropLast(1)},\"slot\":$bad}]"
            assertTrue(bad, h.recent("pc").isEmpty())
        }
        disk["pc"] = JSONArray().put(row.put("slot", 2).put("hosted", false)).toString()
        assertTrue(h.recent("pc").isEmpty())
        assertThrows(IllegalArgumentException::class.java) { h.record("pc", AgentSpec.CODEX, false, "D:/", slot = 2) }
        assertThrows(IllegalArgumentException::class.java) { h.record("pc", AgentSpec.CODEX, true, "D:/", slot = 3) }
        assertThrows(IllegalArgumentException::class.java) { h.remove("pc", first.id, 0) }
        assertThrows(IllegalArgumentException::class.java) { h.retire("pc", first.id, -1) }
    }

    @Test fun sharedPreferencesKeepSeparateShortcutsEvenForIdenticalInstanceAndAgent() {
        val left = store()
        val right = store()
        val key = "a".repeat(32)
        val first = left.record("pc", AgentSpec.CODEX, true, "C:/left", key).first()
        val second = right.record("pc", AgentSpec.CODEX, true, "C:/right", key, 2).first()
        assertNotEquals(first.id, second.id)
        assertEquals(second.id, right.record("pc", AgentSpec.CODEX, true, "C:/right", key, 2).first().id)
        assertEquals(2, store().recent("pc").count { it.resumeTag.isNotEmpty() })
        assertEquals("C:/left", left.recent("pc").single { it.slot == 1 }.directory)
        assertTrue(left.recent("pc").single { it.slot == 2 }.directory.isEmpty())
        assertFalse(disk.getValue("pc").contains("C:/"))
        assertEquals(2, left.retire("pc", second.id).count { it.resumeTag.isNotEmpty() })
        assertEquals(2, right.remove("pc", first.id, 2).size)
        val next = right.record("pc", AgentSpec.CLAUDE, true, "D:/new", "b".repeat(32), 2).first()
        assertEquals(setOf(first.id, next.id), store().recent("pc").filter { it.resumeTag.isNotEmpty() }.map { it.id }.toSet())
        assertEquals(first.id, right.retire("pc", next.id, 2).single { it.resumeTag.isNotEmpty() }.id)
        assertEquals(first.id, right.remove("pc", next.id, 2).single { it.slot == 1 }.id)
    }

    @Test fun historyLimitAndShortcutRetirementAreIndependentPerSlot() {
        val h = store()
        repeat(24) { h.record("pc", AgentSpec.CODEX, true, "C:/left/$it", it.toString(16).padStart(32, '0')) }
        repeat(23) { h.record("pc", AgentSpec.CODEX, true, "C:/right/$it", it.toString(16).padStart(32, '0'), 2) }
        val restored = store().recent("pc")
        for (slot in 1..2) {
            assertEquals(20, restored.count { it.slot == slot })
            assertEquals(1, restored.count { it.slot == slot && it.resumeTag.isNotEmpty() })
        }
        h.clear("pc")
        assertTrue(store().recent("pc").isEmpty())
    }
}
