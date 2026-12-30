package cn.pocket.assistant.updates

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountDevicesTest {

    @Test
    fun parseAccountDevicesJson_sortsOnlineFirstAndPreservesMetadata() {
        val raw = JSONObject(
            """
            {
              "ok": true,
              "server_time": 1798500000,
              "online_ttl_sec": 180,
              "devices": [
                {
                  "device_code": "111222333",
                  "host_name": "OLD-OFFICE-PC",
                  "platform": "windows",
                  "app_version": "0.014-b78",
                  "lan_ips": ["192.168.1.10"],
                  "lan_ipv6s": [],
                  "mesh_ip": "",
                  "stream_port": 21128,
                  "control_port": 21120,
                  "host_id": "h1",
                  "last_seen_at": 1798490000,
                  "online": false
                },
                {
                  "device_code": "444 555 666",
                  "host_name": "HOME-GAMING-PC",
                  "platform": "WINDOWS",
                  "app_version": "0.014-b80",
                  "lan_ips": ["192.0.2.10"],
                  "lan_ipv6s": ["2409:8929:87d:cb23::1234"],
                  "mesh_ip": "100.64.0.8",
                  "stream_port": 21128,
                  "control_port": 21120,
                  "host_id": "h2",
                  "last_seen_at": 1798499990,
                  "online": true
                }
              ]
            }
            """.trimIndent()
        )
        val parsed = PortalBetaClient.parseAccountDevicesJson(raw)
        assertEquals(2, parsed.size)
        assertEquals("444555666", parsed[0].deviceCode)
        assertEquals("HOME-GAMING-PC", parsed[0].hostName)
        assertEquals("windows", parsed[0].platform)
        assertTrue(parsed[0].online)
        assertEquals(listOf("192.0.2.10"), parsed[0].lanIps)
        assertEquals(listOf("2409:8929:87d:cb23::1234"), parsed[0].lanIpv6s)
        assertEquals("100.64.0.8", parsed[0].meshIp)

        assertEquals("111222333", parsed[1].deviceCode)
        assertFalse(parsed[1].online)
    }

    @Test
    fun parseAccountDevicesJson_ignoresMalformedEntries() {
        val raw = JSONObject("""{"ok":true,"devices":[{"device_code":"123","host_name":"bad"}]}""")
        assertTrue(PortalBetaClient.parseAccountDevicesJson(raw).isEmpty())
    }
}
