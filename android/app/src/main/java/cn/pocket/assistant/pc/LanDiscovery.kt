package cn.pocket.assistant.pc

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.security.MessageDigest

/** DNS-SD only suggests a new route. SSH still verifies the original key before login. */
internal object LanDiscovery {
    const val TYPE = "_pangdu-link._tcp"

    fun label(pin: String): String? {
        if (!Regex("SHA256:[A-Za-z0-9+/]{43}").matches(pin)) return null
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(("pangdu-pc-v1|" + pin).toByteArray(Charsets.US_ASCII))
        return "pd-" + digest.take(12).joinToString("") { "%02x".format(it) }
    }

    fun matches(pc: Computer, type: String?, name: String?): Boolean =
        pc.pairedPhone.isNotEmpty() && type?.trim('.')?.equals(TYPE, true) == true &&
            label(pc.fingerprint)?.equals(name, true) == true

    fun propose(pc: Computer, type: String?, name: String?, port: Int, addresses: List<InetAddress>): Computer? {
        if (port != pc.port || !matches(pc, type, name)) return null
        val candidates = addresses.asSequence().filter { address ->
            if (address.isLoopbackAddress || address.isLinkLocalAddress ||
                address.isMulticastAddress || address.isAnyLocalAddress) return@filter false
            val first = address.address[0].toInt() and 255
            when (address) {
                is Inet4Address -> address.isSiteLocalAddress
                is Inet6Address -> first in 0xfc..0xfd || first in 0x20..0x3f
                else -> false
            }
        }.distinctBy { it is Inet6Address }.take(2)
            .sortedBy { (it is Inet6Address) != (':' in pc.host) }
            .mapNotNull { it.hostAddress?.substringBefore('%') }.toList()
        val primary = candidates.firstOrNull() ?: return null
        val backup = candidates.getOrNull(1) ?: pc.altHost.takeIf { it != primary }.orEmpty()
        return pc.copy(host = primary, altHost = backup, lastRoute = "").checked()
    }
}
