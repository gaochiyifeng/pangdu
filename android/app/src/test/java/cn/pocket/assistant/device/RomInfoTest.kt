package cn.pocket.assistant.device

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class RomInfoTest {
    @Test fun namedFirmwareAndFallbacks() {
        val samples = listOf(
            listOf("iQOO","ro.vivo.os.version","OS_5.2","OriginOS","5.2"),
            listOf("OnePlus","ro.oxygen.version","OxygenOS_14.0","OxygenOS","14.0"),
            listOf("OPPO","ro.build.version.opporom","V15.1","ColorOS","15.1"),
            listOf("Redmi","ro.mi.os.version.name","OS2.0","HyperOS","2.0"),
            listOf("POCO","ro.miui.ui.version.name","V14","MIUI","14"),
            listOf("HONOR","ro.build.version.magic","MagicOS_8.1","MagicOS","8.1"),
            listOf("samsung","ro.build.version.oneui","60100","One UI","6.1"),
            listOf("Huawei","hw_sc.build.platform.version","4.2.0","HarmonyOS","4.2.0"),
            listOf("HUAWEI","ro.build.version.emui","EmotionUI_12.0","EMUI","12.0")
        )
        samples.forEach { (brand,key,value,name,version) ->
            val device = RomInfo.detect("", brand, "", "14", mapOf(key to value))
            assertEquals(name, device.name)
            assertEquals(version, device.version)
        }
        assertEquals("Android 13", RomInfo.detect("Google", "", "", "13").label)
        assertEquals("华为 · Android 12", RomInfo.detect("HUAWEI", "", "", "12").label)
        assertEquals("Funtouch OS", RomInfo.detect("vivo", "", "", "15", mapOf(
            "ro.vivo.os.name" to "Funtouch OS", "ro.vivo.os.version" to "15.0")).name)
        assertEquals("HyperOS", RomInfo.detect("Xiaomi", "", "", "15", mapOf(
            "ro.mi.os.version.name" to "OS2", "ro.miui.ui.version.name" to "V14")).name)
    }

    @Test fun configuredStepsAreUniqueAndUseTheRightSystem() {
        val source = listOf("src/main/assets/background_guide.json","app/src/main/assets/background_guide.json")
            .map(::File).first { it.isFile }.readText()
        BackgroundGuide.entries.forEach { vendor ->
            val steps = vendorSteps(vendor, 34, source)
            assertEquals(steps.size, steps.map { it.step }.distinct().size)
            assertEquals(1, steps.count { it.step == GuideStep.POWER })
            assertEquals(1, steps.count { it.step == GuideStep.RESTRICTED })
            assertTrue(steps.none { it.hint == vendor.hints })
            assertTrue(vendor == BackgroundGuide.ANDROID || steps.any { it.candidates.isNotEmpty() })
            assertTrue(vendorSteps(vendor,31,source).none { it.step == GuideStep.RESTRICTED })
            assertEquals(vendor.hints, vendorSteps(vendor,34,"invalid").first().hint)
        }
    }

    @Test fun recordsOnlyTransitionsAndDropsOutdatedOrFutureEntries() {
        val now = 120_000_000L
        val first = recordAccessChange(emptyList(), null, false, now)
        assertTrue(first.isEmpty())
        val off = recordAccessChange(first,true,false,now)
        assertEquals(off, recordAccessChange(off,false,false,now+1))
        val on = recordAccessChange(off,false,true,now+2)
        assertEquals(listOf(false,true),on.map { it.enabled })
        assertEquals(off,recentAccessEvents(on,now))
        assertTrue(recentAccessEvents(on,now+86_400_003L).isEmpty())
        assertEquals(64,recentAccessEvents(List(100) { AccessChange(false,now-it) },now).size)
        assertEquals(AccessPrompt.OFF, accessPrompt(false,false,false))
        assertEquals(AccessPrompt.DISMISSED, accessPrompt(true,false,true))
    }
}
