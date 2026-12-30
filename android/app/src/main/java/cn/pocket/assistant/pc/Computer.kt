package cn.pocket.assistant.pc

import org.json.JSONObject
import java.net.Inet6Address
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/** A saved endpoint is a bookmark. It never carries a secret, a command or an authorization grant. */
internal data class Computer(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val host: String = "",
    val user: String = "",
    val port: Int = 22,
    val desktopPort: Int = 21118,
    val fingerprint: String = "",
    val altHost: String = "",
    val lastConnected: Long = 0L,
    val lastRoute: String = "",
    val pairedPhone: String = "",
    val mode: String = MODE_SSH,
    val relay: String = "",
    val routePolicy: String = ROUTE_AUTO
) {
    val isTunnel: Boolean get() = mode == MODE_TUNNEL

    fun checked(allowLoopbackRelay: Boolean = false): Computer {
        require(name.length in 1..60 && clean(name)) { "请输入电脑名称" }
        require(validHost(host) && (altHost.isEmpty() || validHost(altHost))) { "请填写 IP 地址或主机名，不含协议、路径及端口" }
        require(port in 1..65535 && desktopPort in 1..65535) { "端口应在 1 到 65535 之间" }
        require(clean(user) && user.length <= 100 && user.none { it in "/:?#" }) { "请检查登录名" }
        require(fingerprint.isEmpty() || fingerprint.matches(Regex("SHA256:[A-Za-z0-9+/]{43}"))) { "SSH 指纹格式不正确" }
        require(mode == MODE_SSH || mode == MODE_TUNNEL) { "不支持的连接模式" }
        require(routePolicy in setOf(ROUTE_AUTO, ROUTE_DIRECT, ROUTE_RELAY)) { "不支持的线路策略" }
        require(relay.isEmpty() || runCatching { TunnelClient.normalizeRelayUrl(relay, allowLoopback = allowLoopbackRelay) }.isSuccess) { "加密中继地址格式不正确" }
        require(pairedPhone.isEmpty() || (fingerprint.isNotEmpty() && (isTunnel || user.isNotBlank()) &&
            pairedPhone.matches(Regex("[0-9a-f]{64}")))) { "配对信息不完整，请重新扫码" }
        return this
    }
    fun sameSessionOwner(other:Computer):Boolean = id == other.id && user == other.user &&
        port == other.port && fingerprint == other.fingerprint && pairedPhone == other.pairedPhone &&
        mode == other.mode && (fingerprint.isNotEmpty() || (host == other.host && altHost == other.altHost))
    fun directAddresses() = listOf(host,altHost).filter(String::isNotEmpty).distinctBy { it.lowercase() }
        .sortedBy { it != lastRoute }
    fun desktopAddress(): String {
        require(ip4(host) || ip6(host)) { "桌面直连需要电脑的 IP 地址，可重新扫码更新" }
        return (if (ip6(host)) "[$host]" else host) + ":" + desktopPort
    }
    fun bookmark() = JSONObject().put("id",id).put("name",name).put("host",host)
        .put("user",user).put("port",port).put("desktopPort",desktopPort)
        .put("fingerprint",fingerprint).put("altHost",altHost).put("lastConnected",lastConnected)
        .apply { if (pairedPhone.isNotEmpty()) put("pairedPhone", pairedPhone) }
        .apply { if(lastRoute.isNotEmpty() && lastRoute in directAddresses()) put("lastRoute",lastRoute) }
        .apply { if (isTunnel) put("mode", mode) }
        .apply { if (relay.isNotEmpty()) put("relay", relay) }
        .apply { if (routePolicy != ROUTE_AUTO) put("routePolicy", routePolicy) }

    companion object {
        const val MODE_SSH = "ssh"
        const val MODE_TUNNEL = "tunnel"
        const val ROUTE_AUTO = "auto"
        const val ROUTE_DIRECT = "direct"
        const val ROUTE_RELAY = "relay"

        fun displayName(alias:String, login:String):String =
            alias.trim().ifBlank { login.trim().substringAfterLast('\\').take(60).trimEnd() }

        // A scan may propose new routes. It must never move trust between users or
        // pick the first of several indistinguishable records.
        fun reviewScan(scan:Computer, saved:List<Computer>):Computer? {
            if (scan.fingerprint.isEmpty()) return scan
            val sameHost=saved.filter { it.fingerprint==scan.fingerprint && it.port==scan.port && it.mode==scan.mode }
            val matches=sameHost.filter { it.user==scan.user }
            if (matches.size>1) return null
            val prior=matches.singleOrNull() ?: sameHost.singleOrNull()?.takeIf {
                it.user.isEmpty() && scan.user.isNotEmpty() && it.pairedPhone.isEmpty()
            } ?: return scan
            val defaultLabel=DeviceCode.of(prior)?.let { "电脑 "+DeviceCode.format(it) }
            return scan.copy(id=prior.id, name=if(prior.name==defaultLabel) scan.name else prior.name,
                lastConnected=prior.lastConnected, pairedPhone=prior.pairedPhone,
                routePolicy=prior.routePolicy,
                lastRoute=prior.lastRoute.takeIf { it in scan.directAddresses() }.orEmpty()).checked()
        }

        private val fields = setOf("type","v","host","name","user","port","desktopPort","fingerprint","altHost","mode","relay")
        private fun clean(s:String) = s.none { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
        private fun ip4(s:String):Boolean {
            val p=s.split('.')
            return p.size == 4 && p.all { it.matches(Regex("0|[1-9][0-9]{0,2}")) && it.toInt() <= 255 } &&
                p[0].toInt() in 1..223 && p[0]!="127" && !s.startsWith("169.254.")
        }
        private fun ip6(s:String):Boolean {
            if (':' !in s || !s.matches(Regex("[a-fA-F0-9:]{2,39}"))) return false
            val a=runCatching { InetAddress.getByName(s) }.getOrNull()
            return a is Inet6Address && !a.isAnyLocalAddress && !a.isLoopbackAddress && !a.isMulticastAddress && !a.isLinkLocalAddress
        }
        private fun validHost(s:String):Boolean {
            if (ip4(s) || ip6(s)) return true
            if (s.length !in 1..253 || s.equals("localhost",true) || s.none { it.isLetter() }) return false
            return s.split('.').all { it.matches(Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")) }
        }
        fun decode(raw:String):Computer {
            require(raw.length in 1..2048) { "请使用胖嘟电脑端的二维码" }
            val j=JSONObject(raw)
            require(j.getString("type")=="pangdu-pc" && j.get("v")==1 && j.keys().asSequence().all {it in fields}) { "不支持的电脑连接码" }
            require(listOf("port","desktopPort").all{ !j.has(it)||j.get(it) is Int })
            require(listOf("name","user","host","fingerprint","altHost","mode","relay").all{!j.has(it)||j.get(it) is String})
            return read(j,UUID.randomUUID().toString(),0)
        }
        fun restore(j:JSONObject):Computer {
            val pc = read(j,UUID.fromString(j.getString("id")).toString(),j.optLong("lastConnected"))
            require(!j.has("pairedPhone") || j.get("pairedPhone") is String)
            require(!j.has("routePolicy") || j.get("routePolicy") is String)
            return pc.copy(lastRoute=j.optString("lastRoute").takeIf { it in pc.directAddresses() }.orEmpty(),
                pairedPhone=j.optString("pairedPhone"),
                routePolicy=j.optString("routePolicy", ROUTE_AUTO)).checked()
        }
        private fun read(j:JSONObject,id:String,last:Long) = Computer(id,j.getString("name").trim(),j.getString("host").trim(),
            j.optString("user").trim(),j.optInt("port",22),j.optInt("desktopPort",21118),j.optString("fingerprint"),
            j.optString("altHost").trim(),last,mode=j.optString("mode", MODE_SSH).ifBlank { MODE_SSH },
            relay=j.optString("relay").trim()).checked()
        fun fingerprint(key:ByteArray):String =
            "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(key))
    }
}
