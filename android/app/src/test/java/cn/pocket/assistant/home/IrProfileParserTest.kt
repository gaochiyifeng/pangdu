package cn.pocket.assistant.home

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class IrProfileParserTest {
    private fun profile(): JSONObject = JSONObject("""{"version":1,"name":"Test only","commands":[{"id":"test","name":"Synthetic test; not for a real appliance","carrier_hz":38000,"pattern_us":[100,100]}]}""")
    private fun reject(obj: JSONObject) { try { IrProfileParser.parse(obj.toString()); fail("must reject") } catch (_: IllegalArgumentException) { } }
    private fun command(obj: JSONObject) = obj.getJSONArray("commands").getJSONObject(0)

    @Test fun parsesExactRawTimingsAndPreservesThem() {
        val parsed = IrProfileParser.parse(profile().toString())
        assertEquals(listOf(100, 100), parsed.commands.single().pattern)
        assertEquals(parsed, IrProfileParser.parse(parsed.json().toString()))
    }
    @Test fun rejectsZeroNegativeFractionalAndOversizedTimings() {
        listOf(JSONArray("[0,100]"), JSONArray("[-1,100]"), JSONArray("[100.5,100]"), JSONArray("[1000000,1000000]")).forEach { timings ->
            val p = profile(); command(p).put("pattern_us", timings); reject(p)
        }
    }
    @Test fun rejectsGuessedFormatsAndUnknownFields() {
        val p = profile(); command(p).put("broadlink", "AAECAw=="); reject(p)
        val noTimings = profile(); command(noTimings).remove("pattern_us"); command(noTimings).put("pronto", "0000 006D"); reject(noTimings)
    }
    @Test fun rejectsDuplicateAndUnsafeCommandIds() {
        val duplicate = profile(); duplicate.getJSONArray("commands").put(JSONObject(command(duplicate).toString())); reject(duplicate)
        val unsafe = profile(); command(unsafe).put("id", "../other"); reject(unsafe)
    }
    @Test fun rejectsInvalidFrequencyAndOverlargeProfile() {
        val p = profile(); command(p).put("carrier_hz", 0); reject(p)
        val large = profile().put("name", "a".repeat(IrProfileParser.MAX_BYTES)); reject(large)
    }
}
