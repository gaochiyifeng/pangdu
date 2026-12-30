package cn.pocket.assistant.pc

import com.jcraft.jsch.SocketFactory
import java.io.Closeable
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One numeric address per family for a saved name. Never use DNS to extend the route to
 * a loopback, a link-local device or a multicast destination. No reverse lookups. */
internal fun desktopAddresses(answers:List<InetAddress>):List<String> {
    val usable=answers.filterNot {
        it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress || it.isMulticastAddress ||
            it is Inet4Address && (it.address[0].toInt() and 255) !in 1..223 ||
            it is Inet6Address && (it.scopeId!=0 || it.isIPv4CompatibleAddress)
    }
    return listOfNotNull(usable.firstOrNull { it is Inet6Address }?.hostAddress,
        usable.firstOrNull { it is Inet4Address }?.hostAddress)
}

/** Canonicalize numeric spellings so aliases of one IP cannot consume both route attempts. */
internal fun routeAddressKey(host:String):String {
    val numericIpv6=':' in host && host.matches(Regex("[0-9a-fA-F:.]+"))
    val numericIpv4=host.matches(Regex("[0-9.]+")) && host.split('.').let { parts ->
        parts.size==4 && parts.all { part ->
            part.isNotEmpty() && part.length<=3 && (part.toIntOrNull() ?: -1) in 0..255
        }
    }
    val numeric=numericIpv6 || numericIpv4
    if (!numeric) return host.lowercase()
    return runCatching { InetAddress.getByName(host).hostAddress.substringBefore('%').lowercase() }
        .getOrElse { host.lowercase() }
}

/** Only the selected socket is handed to SSH. DNS and candidate sockets never perform login. */
internal class DirectRoute(
    private val timeout: Int = 8500,
    private val delayMs: Long = 200L,
    private val resolve: ((String)->List<String>)? = null,
    private val dial: (Socket,String,Int,Int)->Unit = { socket,host,port,ms ->
        socket.connect(InetSocketAddress(host,port),ms)
    }
): Closeable {
    private val sockets = mutableSetOf<Socket>()
    private var closed = false
    private fun open() = synchronized(sockets) {
        check(!closed)
        Socket().also { sockets += it }
    }
    private fun release(socket:Socket) {
        synchronized(sockets) { sockets.remove(socket) }
        runCatching { socket.close() }
    }
    override fun close() {
        val current = synchronized(sockets) { closed=true; sockets.toList() }
        current.forEach(::release)
    }

    private data class Target(val name:String,val address:String?)
    private sealed interface Event {
        data class Resolved(val targets:List<Target>):Event
        data class Connected(val name:String,val socket:Socket):Event
    }

    /** A slow DNS lookup cannot block an explicit fallback. One deadline covers resolution and
     * dialing. Only this coordinator opens sockets, so a late DNS answer cannot restart a closed race. */
    fun choose(addresses:List<String>, port:Int, timeoutOverride:Int = timeout): Pair<String,Socket> {
        require(addresses.size in 1..2 && port in 1..65535 && timeoutOverride>0 && delayMs>=0)
        val pool=Executors.newFixedThreadPool(addresses.size*2) { Thread(it,"PangduDirect").apply { isDaemon=true } }
        val completions=ExecutorCompletionService<Result<Event>>(pool)
        val pending=ArrayDeque<Target>()
        for (host in addresses.distinctBy(::routeAddressKey)) {
            val literal=':' in host || host.all { it.isDigit() || it=='.' }
            pending.addLast(Target(host,host.takeIf { literal || resolve==null }))
        }
        val attempted=mutableSetOf<String>()
        val started=mutableListOf<Socket>()
        var winner:Socket?=null
        val stagger=TimeUnit.MILLISECONDS.toNanos(delayMs)
        val deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutOverride.toLong())+stagger
        var next=System.nanoTime()
        var running=0
        try {
            var error:Throwable?=null
            while(running>0 || pending.isNotEmpty()) {
                synchronized(sockets){check(!closed)}
                val now=System.nanoTime()
                val remaining=deadline-now
                if(remaining<=0) throw SocketTimeoutException("direct connect timeout")
                if(pending.isNotEmpty() && (running==0 || now-next>=0)) {
                    val (name,addr)=pending.removeFirst()
                    if(addr==null){
                        completions.submit {
                            runCatching {
                                val ips=checkNotNull(resolve)(name).take(2)
                                if(ips.isEmpty())throw UnknownHostException()
                                Event.Resolved(ips.map{Target(name,it)})
                            }
                        }
                    }else{
                        if(!attempted.add(routeAddressKey(addr))) continue
                        val socket=open()
                        started+=socket
                        val budget=TimeUnit.NANOSECONDS.toMillis(remaining).coerceIn(1L,timeoutOverride.toLong()).toInt()
                        completions.submit {
                            runCatching {
                                dial(socket,addr,port,budget)
                                check(!socket.isClosed)
                                Event.Connected(name,socket)
                            }
                        }
                    }
                    running++
                    next=now+stagger
                    continue
                }
                val wait=minOf(remaining,TimeUnit.MILLISECONDS.toNanos(100),
                    if(pending.isEmpty())remaining else next-now)
                val event=completions.poll(wait,TimeUnit.NANOSECONDS)?:continue
                running--
                val result=event.get()
                when(val item=result.getOrNull()){
                    is Event.Connected -> {
                        synchronized(sockets){check(!closed && !item.socket.isClosed)}
                        winner=item.socket
                        return item.name to item.socket
                    }
                    is Event.Resolved -> item.targets.asReversed().forEach { pending.addFirst(it) }
                    null -> error=result.exceptionOrNull()
                }
                next=System.nanoTime()
            }
            throw error ?: SocketTimeoutException("no address connected")
        } finally {
            started.filterNot{it===winner}.forEach(::release)
            pool.shutdownNow()
        }
    }
}

/** Reuses the exact winning TCP connection, including its resolved IP. No extra dial or DNS lookup. */
internal class ConnectedSocket(private val socket:Socket): SocketFactory {
    override fun createSocket(host:String,port:Int):Socket = socket
    override fun getInputStream(socket:Socket) = socket.getInputStream()
    override fun getOutputStream(socket:Socket) = socket.getOutputStream()
}

internal fun routeLabel(host:String):String {
    if(':' in host) return "IPv6 直连"
    val parts=host.split('.').mapNotNull(String::toIntOrNull)
    return when {
        parts.size!=4->"主机名直连"
        parts[0]==10 || (parts[0]==172 && parts[1] in 16..31) ||
            (parts[0]==192 && parts[1]==168)->"局域网直连"
        else -> "IPv4 直连"
    }
}
