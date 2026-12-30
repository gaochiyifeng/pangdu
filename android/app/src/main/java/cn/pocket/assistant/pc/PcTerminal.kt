package cn.pocket.assistant.pc

import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicBoolean

/** TOFU is deliberately two steps. An unknown key never enters authentication. */
internal class PcHostKeys(private val pinned:String):HostKeyRepository {
    @Volatile var presented = ""
        private set
    override fun check(host:String,key:ByteArray):Int {
        presented = Computer.fingerprint(key)
        return when {
            pinned.isEmpty() -> HostKeyRepository.NOT_INCLUDED
            pinned == presented -> HostKeyRepository.OK
            else -> HostKeyRepository.CHANGED
        }
    }
    override fun add(hostkey:HostKey?, userinfo:UserInfo?) = Unit
    override fun remove(host:String?,type:String?) = Unit
    override fun remove(host:String?,type:String?,key:ByteArray?) = Unit
    override fun getKnownHostsRepositoryID()="Pangdu"
    override fun getHostKey() = emptyArray<HostKey>()
    override fun getHostKey(host:String?, type:String?) = emptyArray<HostKey>()
}

internal class IdentityReview(val actual:String,val changed:Boolean):Exception()
internal fun pcError(e:Throwable):String {
    val causes = generateSequence(e){it.cause}.take(6).toList()
    val reason = causes.joinToString { it.message.orEmpty() }
    return when {
        e is RelayRejectedException -> e.message ?: "加密中继连接失败"
        e is IdentityReview && e.changed -> "电脑的身份已变化，已拒绝连接。请在电脑上核对身份后重新添加。"
        e is IdentityReview -> "首次连接，请核对电脑的 SSH 指纹"
        causes.any{it is UnknownHostException} -> "找不到主机名，请检查地址或重新扫码"
        causes.any{it is NoRouteToHostException} -> "电脑不可达。请检查网络能否互访，已配对时可点「同网查找新地址」。"
        causes.any{it is SocketTimeoutException} || reason.contains("timeout",true) -> "连接超时。请确认电脑未休眠、地址正确并允许同网访问。"
        causes.any{it is ConnectException} -> "无法连接。请在电脑「连接检查」核对 OpenSSH 服务和端口。"
        reason.contains("Auth fail",true) -> "登录失败，请核对 Windows 用户名和登录方式"
        reason.contains("negotiat",true) -> "SSH 协商失败，请检查电脑是否支持最新加密协议"
        else -> "连接中断，请检查电脑和网络后重试"
    }
}

internal fun hostedAgentProgram(slot: Int = 1): String = when (slot) {
    1 -> ".\\pangdu-link.exe --acp"
    2 -> ".\\pangdu-link.exe --acp-2"
    else -> throw IllegalArgumentException("电脑智能体槽位无效")
}

internal fun agentProgram(agent: AgentSpec, hosted: Boolean = false, slot: Int = 1): String {
    if (hosted) return hostedAgentProgram(slot)
    require(slot == 1 && !agent.hostedOnly) { "此槽位或工具需要电脑授权托管" }
    return agent.command
}

internal class PcTerminal:Closeable {
    @Volatile private var session:Session?=null
    @Volatile private var shell:ChannelShell?=null
    @Volatile private var sink:OutputStream?=null
    @Volatile private var programChannel:com.jcraft.jsch.ChannelExec?=null
    @Volatile private var tunnel:AndroidTunnelSession?=null
    @Volatile private var tunnelStream:AndroidTunnelStream?=null
    @Volatile private var pendingDial:Closeable?=null
    val transferOpen: Boolean get() = connected && (tunnelStream?.isOpen == true ||
        programChannel?.let { it.isConnected && !it.isClosed && !it.isEOF } == true)
    private val closed = AtomicBoolean(false)
    private val route = DirectRoute(resolve = { desktopAddresses(java.net.InetAddress.getAllByName(it).toList()) })
    @Volatile var routeKind:String?=null
        private set
    @Volatile var presentedAt: String? = null
        private set
    val connected get()=(tunnel?.connected==true || session?.isConnected==true) && !closed.get()

    /** Try only user-supplied endpoints. Never retry credentials or a changed host key. */
    fun connect(pc:Computer,pass:ByteArray?,identity:com.jcraft.jsch.Identity?=null,
                proof:PhoneProof?=null,inviteCode:String="",allowLoopbackRelay:Boolean=false):String {
        if (pc.isTunnel) {
            try {
                pc.checked(allowLoopbackRelay)
                check(!closed.get())
                val connectedTunnel = TunnelClient.connect(
                    pc, route, proof, inviteCode, allowLoopbackRelay,
                    onCancelable = { c ->
                        pendingDial = c
                        if (closed.get()) runCatching { c.close() }
                    },
                    onPresented = { presentedAt = it }
                )
                pendingDial = null
                if (closed.get()) {
                    connectedTunnel.session.close()
                    error("连接已取消")
                }
                tunnel = connectedTunnel.session
                routeKind = connectedTunnel.routeKind
                presentedAt = connectedTunnel.endpoint
                return connectedTunnel.endpoint
            } finally {
                pendingDial = null
                pass?.fill(0)
            }
        }
        try {
            pc.checked()
            require(pc.user.isNotBlank())
            // Class loading and provider discovery on a cold process can consume much of
            // a server's handshake window. Prepare the local clients before connecting.
            val hosts=pc.directAddresses().associateWith { address ->
                check(!closed.get())
                val verify=PcHostKeys(pc.fingerprint)
                val client=JSch()
                client.hostKeyRepository=verify
                val s=client.getSession(pc.user,address,pc.port)
                scopeKexChecks(s)
                s.setConfig("StrictHostKeyChecking","yes")
                s.setConfig("PreferredAuthentications",if(identity==null)"password" else "publickey")
                s.setConfig("server_host_key","ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521,rsa-sha2-512,rsa-sha2-256,ssh-ed25519")
                s.setConfig("MaxAuthTries","1")
                s.serverAliveInterval=15000
                s.serverAliveCountMax=3
                Triple(client,s,verify)
            }.toMutableMap()
            prepareSshClasses()
            while(hosts.isNotEmpty()) {
                check(!closed.get())
                val (address, socket)=route.choose(hosts.keys.toList(),pc.port)
                val (client,s,verify)=checkNotNull(hosts.remove(address))
                session=s
                try {
                    check(!closed.get())
                    if(identity!=null)client.addIdentity(identity,null)
                    s.setSocketFactory(ConnectedSocket(socket))
                    if(pc.fingerprint.isNotEmpty() && pass!=null) s.setPassword(pass.copyOf())
                    s.connect(8500)
                    check(!closed.get())
                    routeKind=socket.inetAddress?.hostAddress?.let(::routeLabel)
                    return address
                } catch(t:Exception) {
                    s.disconnect()
                    runCatching { socket.close() }
                    if(verify.presented.isNotEmpty()) presentedAt=address
                    if(verify.presented.isNotEmpty() && verify.presented!=pc.fingerprint)
                        throw IdentityReview(verify.presented,pc.fingerprint.isNotEmpty())
                    if(verify.presented.isNotEmpty() || hosts.isEmpty() || closed.get()) throw t
                }
            }
            error("未选择电脑")
        } finally { pass?.fill(0) }
    }
    private fun openTunnelChannel(channel:String, cols:Int=80, rows:Int=24):InputStream {
        val activeTunnel = checkNotNull(tunnel)
        val st = activeTunnel.openStream(channel, cols, rows)
        tunnelStream = st
        sink = st.outputStream
        return st.inputStream
    }
    fun shell(cols:Int,rows:Int):InputStream {
        if (tunnel != null) return openTunnelChannel("shell", cols, rows)
        val ch=checkNotNull(session).openChannel("shell") as ChannelShell
        shell=ch
        ch.setPtyType("xterm-256color",cols,rows,0,0)
        val input=ch.inputStream
        sink=ch.outputStream
        ch.connect(9000)
        return input
    }
    fun launch(agent:AgentSpec,hosted:Boolean=false,slot:Int=1):InputStream {
        if (tunnel != null) {
            require(hosted) { "免配置加密模式请使用电脑托管智能体" }
            return openTunnelChannel(if (slot == 2) "acp-2" else "acp-1")
        }
        return openProgram(agentProgram(agent, hosted, slot))
    }
    fun inventory():InputStream =
        if (tunnel != null) openTunnelChannel("inventory") else openProgram(".\\pangdu-link.exe --inventory")
    fun hostedWorkspace(slot:Int=1):InputStream =
        if (tunnel != null) openTunnelChannel(if (slot == 2) "acp-2" else "acp-1") else openProgram(hostedAgentProgram(slot))
    fun phoneChallenge(enroll:Boolean):InputStream =
        if (tunnel != null) openTunnelChannel(if (enroll) "pair-phone" else "verify-phone")
        else openProgram(if(enroll) ".\\pangdu-link.exe --pair-phone" else ".\\pangdu-link.exe --verify-phone")
    // End only the completed project lookup. The next exec gets its own challenge.
    fun finishProjectLookup() {
        val tStream = tunnelStream
        if (tStream != null) {
            tunnelStream = null
            sink = null
            tStream.close()
            return
        }
        val command = checkNotNull(programChannel)
        programChannel = null
        sink = null
        command.disconnect()
    }
    fun preview():InputStream =
        if (tunnel != null) openTunnelChannel("host-terminal") else openProgram(".\\pangdu-link.exe --host-terminal")
    fun fileTransfer():InputStream =
        if (tunnel != null) openTunnelChannel("transfer-file") else openProgram(".\\pangdu-link.exe --transfer-file")
    @Synchronized fun writeFileBlock(bytes:ByteArray,offset:Int,size:Int) {
        require(size in 1..32768)
        val output=checkNotNull(sink)
        output.write(bytes,offset,size)
        output.flush()
    }
    fun desktop():InputStream =
        if (tunnel != null) openTunnelChannel("desktop") else openProgram(".\\pangdu-link.exe --desktop")
    private fun openProgram(program:String):InputStream {
        val ch=checkNotNull(session).openChannel("exec") as com.jcraft.jsch.ChannelExec
        programChannel=ch
        ch.setCommand(program)
        ch.setPty(false)
        val input=ch.inputStream
        sink=ch.outputStream
        ch.connect(9000)
        return input
    }
    fun resize(cols:Int,rows:Int) {
        val tStream = tunnelStream
        val activeTunnel = tunnel
        if (activeTunnel != null && tStream != null) {
            activeTunnel.resize(tStream.streamId, cols, rows)
            return
        }
        shell?.setPtySize(cols,rows,0,0)
    }
    @Synchronized fun write(text:String) {
        val output=checkNotNull(sink)
        output.write(text.toByteArray())
        output.flush()
    }
    override fun close() {
        closed.set(true)
        route.close()
        pendingDial?.let { runCatching { it.close() } }
        pendingDial=null
        sink=null
        programChannel=null
        tunnelStream?.close()
        tunnelStream=null
        tunnel?.close()
        tunnel=null
        session?.disconnect()
    }
}

// Prepare only JSch's configured classes. No private keys, network, negotiated state or cached
// session. Each real connection still performs the library's own full compatibility checks.
private val localSshClasses = lazy {
    val names = listOf("CheckKexes", "CheckCiphers", "CheckSignatures", "kex", "server_host_key",
        "cipher.c2s", "mac.c2s").flatMap { JSch.getConfig(it).orEmpty().split(',') } +
        listOf("random", "xdh", "mlkem768", "sha-256", "sha-512", "ecdh-sha2-nistp")
    names.distinct().mapNotNull { JSch.getConfig(it) }.distinct().forEach { name ->
        if(name.startsWith("com.jcraft.jsch.")) {
            try { Class.forName(name, true, JSch::class.java.classLoader) }
            catch (_: ClassNotFoundException) { /* optional provider */ }
            catch (_: LinkageError) { /* optional provider */ }
        }
    }
}

internal fun prepareSshClasses() { localSshClasses.value }

// JSch 0.2.26 tries every CheckKexes entry, including key generation for algorithms it
// will never offer. Only the local availability probes are scoped. Never edit kex itself
// or cache an availability result across sessions or security providers.
internal fun scopeKexChecks(session:Session) {
    val offered=session.getConfig("kex") ?: return
    val checks=session.getConfig("CheckKexes") ?: return
    val shortlist=applicableKexChecks(offered,checks)
    if(shortlist!=checks) session.setConfig("CheckKexes",shortlist)
}

internal fun applicableKexChecks(offered:String,checks:String):String {
    val proposals=offered.split(',')
    val probes=checks.split(',')
    if((proposals+probes).any { it.isBlank() || it!=it.trim() || it.first() in "+-^" || '*' in it })return checks
    return probes.filter { it in proposals }.joinToString(",").ifEmpty { checks }
}
