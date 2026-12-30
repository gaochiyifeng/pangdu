package cn.pocket.assistant.pc

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/** The nine digits narrow the list. Only a verified SSH host key identifies the endpoint. */
internal object DeviceCode {
    private val validLabel=Regex("pd-[0-9a-f]{24}")
    private val validInput=Regex("[1-9][0-9]{2} ?[0-9]{3} ?[0-9]{3}")
    fun digits(text:String):String?=text.takeIf(validInput::matches)?.replace(" ","")
    fun format(value:String)=value.chunked(3).joinToString(" ")
    fun fromLabel(label:String?):String? {
        if(label==null || !validLabel.matches(label))return null
        return (label.substring(3,15).toLong(16)%900_000_000L+100_000_000L).toString()
    }
    fun of(pc:Computer)=fromLabel(LanDiscovery.label(pc.fingerprint))
    fun ofFingerprint(fingerprint:String)=fromLabel(LanDiscovery.label(fingerprint))
    fun saved(value:String,bookmarks:List<Computer>):List<Computer> {
        val exact=digits(value)?:return emptyList()
        return bookmarks.filter { of(it)==exact }
    }
    fun matches(value:String,type:String?,name:String?):Boolean {
        val code=digits(value)?:return false
        return type?.trim('.')?.equals(LanDiscovery.TYPE,true)==true && fromLabel(name)==code
    }

    fun onLink(address:InetAddress,local:InetAddress,prefix:Int):Boolean {
        if(address==local || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isMulticastAddress || address.isAnyLocalAddress)return false
        val ip=address.address
        val own=local.address
        if(ip.size!=own.size || prefix !in 1..ip.size*8)return false
        val first=ip[0].toInt() and 255
        when(address) {
            is Inet4Address -> if(!address.isSiteLocalAddress || prefix<8)return false
            is Inet6Address -> if(prefix<32 || (first !in 0xfc..0xfd && first !in 0x20..0x3f))return false
            else -> return false
        }
        fun bit(bytes:ByteArray,i:Int)=(bytes[i/8].toInt() ushr (7-i%8)) and 1
        if((0 until prefix).any { bit(ip,it)!=bit(own,it) })return false
        if(address is Inet4Address && prefix<31){
            val hostBits=prefix until 32
            if(hostBits.all{bit(ip,it)==0} || hostBits.all{bit(ip,it)==1})return false
        }
        return true
    }

    data class Candidate(val code:String,val label:String,val host:String,val port:Int) {
        fun unverified(name:String,user:String):Computer {
            require(matches(code,LanDiscovery.TYPE,label) && user.isNotBlank())
            return Computer(name=Computer.displayName(name,user),host=host,port=port,user=user.trim()).checked()
        }
        fun verified(pc:Computer,actual:String,bookmarks:List<Computer>):Computer? {
            if(pc.host!=host || pc.port!=port || pc.altHost.isNotEmpty() || pc.fingerprint.isNotEmpty() ||
                pc.pairedPhone.isNotEmpty() || !matches(code,LanDiscovery.TYPE,label) ||
                LanDiscovery.label(actual)!=label || saved(code,bookmarks).isNotEmpty()) return null
            if(bookmarks.any { it.port==port && it.fingerprint.isNotEmpty() &&
                    it.fingerprint!=actual && host in it.directAddresses() })return null
            return pc.copy(fingerprint=actual).checked()
        }
    }

    fun candidate(code:String,type:String?,label:String?,port:Int,addresses:List<InetAddress>,
                  links:List<Pair<InetAddress,Int>>):Candidate? {
        val exact=digits(code)?:return null
        if(!matches(exact,type,label) || port !in 1..65535)return null
        val local=addresses.distinct().filter { peer -> links.any{ (address,prefix)->onLink(peer,address,prefix) } }
        // The Windows publisher can list one IPv4 and one IPv6 address. Never race a second address.
        if(local.count{it is Inet4Address}>1 || local.count{it is Inet6Address}>1)return null
        val primary=local.firstOrNull{it is Inet4Address}?:local.singleOrNull()?:return null
        return Candidate(exact,checkNotNull(label),primary.hostAddress?.substringBefore('%')?:return null,port)
    }
}
