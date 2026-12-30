package cn.pocket.assistant

import org.junit.Assert.*
import org.junit.Test
import java.net.URI
import java.net.URLDecoder

class TravelLinksTest {
    private fun parameters(uri: URI) = uri.rawQuery.split('&').associate {
        it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
    }
    @Test fun keywordIsAlwaysEscapedOnceAndCannotChangeProvider() {
        val name = "北京 西站 A+B&src=0#南广场"
        val uri = URI(TravelLinks.place(" $name "))
        assertEquals("https", uri.scheme)
        assertEquals("uri.amap.com", uri.host)
        assertEquals(name, parameters(uri)["keyword"])
        assertEquals("pangdu", parameters(uri)["src"])
        assertNull(uri.fragment)
    }
    @Test fun routesPreserveChineseAndRespectExplicitAppOrWebChoice() {
        for (mode in TravelMode.entries) {
            val web = URI(TravelLinks.route("上海虹桥站", "上海外滩", mode, false))
            val app = URI(TravelLinks.route("上海虹桥站", "上海外滩", mode, true))
            assertEquals("https", web.scheme)
            assertEquals("api.map.baidu.com", web.host)
            assertEquals("html", parameters(web)["output"])
            assertEquals("baidumap", app.scheme)
            for (route in listOf(web, app)) {
                val data = parameters(route)
                assertEquals("上海虹桥站", data["origin"])
                assertEquals("上海外滩", data["destination"])
                assertEquals(mode.mode, data["mode"])
                assertFalse(data.containsKey("location"))
            }
        }
    }
    @Test fun missingOrConfusingLocationsAreRejectedLocally() {
        for (bad in listOf("", "   ", "城\n市", "\u202e站", "站".repeat(101))) {
            assertFalse(TravelLinks.valid(bad))
            assertTrue(runCatching { TravelLinks.place(bad) }.isFailure)
        }
        assertTrue(runCatching { TravelLinks.route("站", "站 ", TravelMode.Walking, true) }.isFailure)
    }
    @Test fun unknownCitiesNeverGuessAWeatherStation() {
        assertEquals("https://www.weather.com.cn/weather/101010100.shtml", TravelLinks.forecast(" 北京市 "))
        assertEquals("https://www.weather.com.cn/weather/101130101.shtml", TravelLinks.forecast("乌鲁木齐"))
        assertNull(TravelLinks.forecast("未收录的区县"))
        assertNull(TravelLinks.forecast("北京&location=1"))
        assertEquals("e.weather.com.cn", URI(TravelLinks.weatherCities).host)
        assertNull(URI(TravelLinks.weatherCities).query)
        assertEquals("mobile.12306.cn", URI(TravelLinks.train).host)
        assertNull(URI(TravelLinks.train).query)
    }
}
