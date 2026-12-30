package cn.pocket.assistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.pocket.assistant.home.SmartIrCatalog
import cn.pocket.assistant.home.SmartIrKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Online integration check against the fixed public source. Never imports or sends a command. */
@RunWith(AndroidJUnit4::class)
class PublicIrCatalogInstrumentedTest {
    @Test fun actualPublicDirectoriesAndSelectedFilesParseOnAndroid() = runBlocking {
        val catalog = SmartIrCatalog()
        for (kind in SmartIrKind.entries) {
            val entries = catalog.index(kind)
            assertTrue("Public directory must contain supported models", entries.isNotEmpty())
            val fixture = entries.first { it.code == 1000 }
            val preset = catalog.preset(fixture)
            assertTrue(preset.commands.isNotEmpty())
            val command = preset.commands.first { it.path == "off" }
            val raw = SmartIrCatalog.profile(preset, setOf(command.path), "在线解析测试", 38000)
            assertEquals(1, raw.commands.size)
            assertTrue(raw.commands.first().pattern.sumOf { it.toLong() } < 2_000_000)
        }
    }
}
