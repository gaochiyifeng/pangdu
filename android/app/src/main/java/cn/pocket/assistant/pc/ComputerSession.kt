package cn.pocket.assistant.pc

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.Context
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStream
import java.util.concurrent.Executors

/** An interrupted or unrecognized helper response says nothing about the saved grant. */
internal fun invalidatesHostedGrant(error: Throwable): Boolean =
    error is HostedRejoin.Stale || (error is PairingRejected && error.reason == PairingRejected.Reason.DENIED)

/** One immutable transport slot per ViewModel. Only the computer address book is shared. */
internal class ComputerSession @JvmOverloads constructor(app:Application, val slot:Int=1):AndroidViewModel(app) {
    init { require(slot in 1..2) }
    private var peerSlot:ComputerSession?=null
    fun linkSlots(other:ComputerSession) {
        require(other.slot!=slot)
        check((peerSlot==null || peerSlot===other) && (other.peerSlot==null || other.peerSlot===this))
        peerSlot=other
        other.peerSlot=this
        other.computers=computers
    }

    // Never save drafts, project paths, approvals or passwords in an Activity bundle.
    val consoleDraft=mutableStateOf("")
    private var form:ComputerForm?=null
    var material by mutableStateOf<UploadDraft?>(null)
        private set
    private var attachedGrant by mutableStateOf<String?>(null)
    val materialTarget: String?
        get() = attachedGrant?.takeIf { slot == 1 && connected && hosted && mode != null && ready &&
            !awaiting && !ending && !viewing && !desktop && activeVisit != null && proposal == null &&
            permission == null && requestId == null && wire?.instance == it && material?.forComputer(selected) == true }

    // Rotation may retain only the receipt, never a stream, activity or file contents.
    private var pendingUpload by mutableStateOf<ConfirmedUpload?>(null)

    private fun canUseMaterial(pc: Computer) = slot == 1 && !starting && active == null &&
        pc.pairedPhone.isNotBlank() && pc.fingerprint.isNotBlank() && (pc.isTunnel || pc.user.isNotBlank()) &&
        selected?.sameSessionOwner(pc) == true && computers.any { it.sameSessionOwner(pc) }

    fun keepUpload(item: ConfirmedUpload) {
        if (form?.tool == ComputerTool.FILES && canUseMaterial(item.owner) &&
            item.uri.scheme == "content" && VerifiedUploadText.problem(item.offer) == null) pendingUpload = item
    }

    fun uploadFor(pc: Computer): ConfirmedUpload? = pendingUpload?.takeIf {
        form?.tool == ComputerTool.FILES && it.owner.sameSessionOwner(pc) && canUseMaterial(pc)
    }

    fun discardUpload() { pendingUpload = null }

    fun prepareMaterial(pc: Computer, name: String, text: String): Boolean {
        if (!canUseMaterial(pc)) return false
        val draft = UploadDraft.create(pc, name, text) ?: return false
        discardUpload()
        material = draft
        loginForm(null).apply { tool = ComputerTool.AI; hosted = true }
        return true
    }

    fun discardMaterial() { discardUpload(); material = null }

    /** Only deliberate confirmation on the same live grant may send the body. */
    fun sendMaterial(item: UploadDraft, target: String, question: String): Boolean {
        if (item !== material || target != materialTarget) return false
        val agent = wire ?: return false
        if (agent.busy || agent.failed || !agent.ready || agent.instance != target) return false
        val frame = agent.prompt(item.prompt(question) ?: return false)
        discardMaterial()
        append("\n我 · $question\n附件 · " + item.name + "\n")
        write(frame)
        refreshAgent()
        return true
    }
    fun loginForm(fromChat:AgentSpec?):ComputerForm =
        form ?: ComputerForm(stagedVisit,fromChat,slot).also { next ->
            detectedWorkspace?.takeIf { it.slot==slot && stagedVisit==null }?.let(next::useWorkspace)
            form=next
        }

    private val prefs = app.getSharedPreferences("pc_bookmarks",Context.MODE_PRIVATE)
    private val visits = AgentHistory(
        { prefs.getString("visits_" + it, null) },
        { id, data -> prefs.edit().putString("visits_" + id, data).apply() }
    )
    var agentHistory by mutableStateOf<List<AgentVisit>>(emptyList())
        private set
    var activeVisit by mutableStateOf<String?>(null)
        private set
    var stagedVisit by mutableStateOf<AgentVisit?>(null)
        private set
    var visitSelection by mutableIntStateOf(0)
        private set
    private var pendingDirectory: String? = null

    fun useVisit(pcId: String, id: String) {
        if (selected?.id != pcId || starting || proposal != null || permission != null ||
            activeVisit == id || (connected && (mode == null || !ready))) return
        val target = agentHistory.singleOrNull { it.id == id && it.slot==slot } ?: return
        if (connected) disconnect()
        terminal = ""
        stagedVisit = target
        form=null
        detectedWorkspace=null
        visitSelection++
        status = if (target.directory.isEmpty()) "请重新填写工作目录，再确认连接" else "请核对工作目录，再确认连接"
    }

    fun removeVisit(pcId: String, id: String) {
        if (selected?.id != pcId || activeVisit == id || agentHistory.none { it.id==id && it.slot==slot }) return
        if (stagedVisit?.id == id) { stagedVisit = null; form=null; visitSelection++ }
        agentHistory = visits.remove(pcId, id, slot).filter { it.slot==slot }
    }
    var computers by mutableStateOf(runCatching {
        val array=JSONArray(prefs.getString("contacts","[]"))
        List(array.length()){ Computer.restore(array.getJSONObject(it)) }
    }.getOrDefault(emptyList()))
        private set
    var selected by mutableStateOf<Computer?>(null)
        private set
    var status by mutableStateOf("")
    var connected by mutableStateOf(false)
        private set
    var starting by mutableStateOf(false)
        private set
    var terminal by mutableStateOf("")
        private set
    var mode by mutableStateOf<AgentSpec?>(null)
        private set
    var permission by mutableStateOf<AgentPermission?>(null)
        private set
    var events by mutableStateOf<List<AgentEvent>>(emptyList())
        private set
    var awaiting by mutableStateOf(false)
        private set
    var ready by mutableStateOf(false)
        private set
    var review by mutableStateOf<String?>(null)
        private set
    var publicLine by mutableStateOf("")
        private set
    var hasKey by mutableStateOf(false)
    var preferKey by mutableStateOf(false)
        private set
    var detectedWorkspace by mutableStateOf<HostedWorkspace?>(null)
        private set
    var workspaceRevision by mutableIntStateOf(0)
        private set
    var report by mutableStateOf<HostedReport?>(null)
        private set
    var savingReport by mutableStateOf(false)
        private set
    var reportReceipt by mutableStateOf("")
        private set
    private class Fetch(val target:HostedReport, val answer:(ByteArray?)->Unit)
    private var fetching:Fetch?=null
    private var fetchTimer:Job?=null
    var inventory by mutableStateOf<Map<AgentSpec,String>?>(null)
        private set
    var hosted by mutableStateOf(false)
        private set
    var viewing by mutableStateOf(false)
        private set
    private val terminalPins=mutableStateMapOf<String,String>()
    private var terminalPeer:TerminalViewer?=null
    var terminalCanAsk by mutableStateOf(false)
        private set
    var terminalCanWrite by mutableStateOf(false)
        private set
    var terminalSending by mutableStateOf(false)
        private set
    var inputRevision by mutableIntStateOf(0)
        private set

    fun terminalLabel(id:String)=terminalPins[id]?.take(8)
    fun forgetTerminal(id:String) {
        if(selected?.id!=id || active!=null || starting)return
        terminalPins.remove(id)
        status="下次连接将重新核对终端"
    }
    private fun refreshTerminal(viewer:TerminalViewer) {
        terminalCanAsk=viewer.canAsk
        if(terminalCanWrite!=viewer.writable)inputRevision++
        terminalCanWrite=viewer.writable
        terminalSending=viewer.sending
        status=viewer.notice
    }
    private fun clearTerminal() {
        if(!viewing)return
        terminalPeer?.close()
        terminalPeer=null
        terminalCanAsk=false
        terminalCanWrite=false
        terminalSending=false
        inputRevision++
        viewing=false
        terminal=""
    }

    // Direct user gestures only. No outbox, automatic retry, agent or chat access.
    fun hostedInput(text:String?=null):Boolean {
        val peer=terminalPeer?:return false
        val client=active?:return false
        if(!connected || !viewing)return false
        val frame=(if(text==null)peer.requestInput() else peer.line(text))?:return false
        refreshTerminal(peer)
        viewModelScope.launch {
            if(active!==client || peer!==terminalPeer)return@launch
            val failed=withContext(Dispatchers.IO){runCatching{client.write(frame)}.isFailure}
            if(failed && active===client && terminalPeer===peer) {
                disconnect()
                status="发送未确认，请先核对电脑上的结果。不会自动重发。"
            }
        }
        return true
    }
    var desktop by mutableStateOf(false)
        private set
    var image by mutableStateOf<Bitmap?>(null)
        private set
    var frameId by mutableStateOf(0)
        private set
    var control by mutableStateOf(false)
        private set
    private var displayWire:DesktopWire?=null
    var desktopProfile by mutableStateOf(DisplayProfile.AUTO)
    var displayStats by mutableStateOf("")
        private set
    var frameStalled by mutableStateOf(false)
        private set
    var profileAvailable by mutableStateOf(false)
        private set
    var extendedInput by mutableStateOf(false)
        private set
    var desktopOffer by mutableStateOf<DesktopTextOffer?>(null)
        private set
    fun resolveDesktopOffer(offer: DesktopTextOffer, accept: Boolean): String? {
        if (desktopOffer !== offer) return null
        desktopOffer = null
        return displayWire?.resolveOffer(offer, accept && desktop && control && connected && !frameStalled)
    }
    private fun clearScreen(){
        desktopOffer = null
        desktop=false; image=null; frameId=0; control=false; displayWire=null; frameStalled=false
        displayStats=""; profileAvailable=false; extendedInput=false; desktopProfile=DisplayProfile.AUTO
    }
    fun gesture(id:Int,action:String,x:Int,y:Int,text:String):Boolean {
        if(!desktop||!control||!connected||id!=frameId)return false
        val frame=displayWire?.gesture(id,action,x,y,text)?:return false
        write(frame)
        return true
    }
    private val output=Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private var active:PcTerminal?=null
    private var wire:AgentWire?=null
    private var requestId:String?=null
    private var shareReply=false
    var proposal by mutableStateOf<PcRequest?>(null)
        private set
    private var reading:Job?=null
    private var cols=60
    private var rows=25
    private var console:TerminalBuffer?=null
    var routeDescription by mutableStateOf("")
        private set

    private fun save(list:List<Computer>){
        computers=list
        peerSlot?.let { peer ->
            peer.computers=list
            val chosen=peer.selected
            if(chosen!=null && !peer.connected && !peer.starting) {
                list.firstOrNull { it.sameSessionOwner(chosen) }?.let { peer.selected=it }
            }
        }
        prefs.edit().putString("contacts",JSONArray(list.map {it.bookmark()}).toString()).apply()
    }
    private fun revokePeer(id:String) {
        peerSlot?.let { peer ->
            if(peer.selected?.id==id) peer.select(null)
            peer.terminalPins.remove(id)
        }
    }
    fun remember(pc:Computer){
        pc.checked()
        val prior=computers.firstOrNull { it.id == pc.id }
        if(prior!=null && prior.pairedPhone.isNotEmpty()) {
            require(prior.pairedPhone==pc.pairedPhone && prior.fingerprint==pc.fingerprint &&
                prior.user==pc.user && prior.port==pc.port) { "已配对的账号和身份不能直接替换，请先移除原电脑" }
        }
        if (prior!=null && !prior.sameSessionOwner(pc)) {
            revokePeer(pc.id)
            visits.clear(pc.id)
            terminalPins.remove(pc.id)
        }
        if(computers.any{it.id==pc.id && it!=pc})PcRequests.forget(pc.id)
        check(computers.size<100 || computers.any{it.id==pc.id}) { "最多保存 100 台电脑" }
        save(listOf(pc)+computers.filterNot{it.id==pc.id})
        select(pc)
    }
    fun select(pc:Computer?){
        if(pc!=selected){disconnect();terminal="";mode=null;inventory=null;detectedWorkspace=null;form=null}
        selected=pc;review=null;publicLine="";status="";hasKey=false;preferKey=false
        stagedVisit = null
        agentHistory = pc?.let { visits.recent(it.id) }.orEmpty().filter { it.slot==slot }
        if(pc!=null)viewModelScope.launch{
            val present=withContext(Dispatchers.IO){PhoneLoginChoice.inspect(getApplication<Application>(),pc)}
            if(selected?.sameSessionOwner(pc)==true){hasKey=present.first;preferKey=present.second}
        }
    }
    fun forget(pc:Computer) {
        revokePeer(pc.id)
        PhoneLoginChoice.clear(getApplication<Application>(),pc.id)
        prefs.edit().remove("presence_"+pc.id).remove("presence_refresh_"+pc.id)
            .remove("presence_list_"+pc.id).apply()
        visits.clear(pc.id)
        terminalPins.remove(pc.id)
        PcRequests.forget(pc.id)
        if(selected?.id==pc.id)select(null)
        save(computers.filterNot{it.id==pc.id})
        viewModelScope.launch(Dispatchers.IO){
            runCatching{PhoneKey.remove(pc.id)}
            runCatching{PairingKey.remove(pc.id)}
        }
    }
    fun directory(pc:Computer):String = if(pc.pairedPhone.isEmpty()) "" else
        prefs.getString("presence_"+pc.id,"").orEmpty()

    fun directory(pc:Computer,url:String){
        require(pc.pairedPhone.isNotBlank() && pc==selected && pc in computers)
        val edit=prefs.edit()
        val origin=if(url.isBlank())"" else Presence.origin(url)
        if(origin.isEmpty() || origin!=directory(pc))
            edit.remove("presence_refresh_"+pc.id).remove("presence_list_"+pc.id)
        if(origin.isEmpty()) edit.remove("presence_"+pc.id)
        else edit.putString("presence_"+pc.id,origin)
        edit.apply()
    }

    fun refreshEnabled(pc:Computer):Boolean = directory(pc).isNotEmpty() &&
        prefs.getString("presence_refresh_"+pc.id,null)==directory(pc)

    // List permission is independent of the login page. A changed URL or pairing must opt in again.
    private fun listGrant(pc:Computer,origin:String) = JSONArray(listOf(
        origin,pc.id,pc.fingerprint,pc.pairedPhone,pc.user,pc.port
    )).toString()

    fun listRefreshEnabled(pc:Computer,origin:String=directory(pc)):Boolean =
        origin.isNotEmpty() && pc.pairedPhone.isNotBlank() && pc in computers &&
            origin==directory(pc) && prefs.getString("presence_list_"+pc.id,null)==listGrant(pc,origin)

    fun setListRefreshEnabled(pc:Computer,enabled:Boolean){
        val origin=directory(pc)
        require(origin.isNotBlank() && pc==selected && pc in computers)
        val edit=prefs.edit()
        if(enabled) edit.putString("presence_list_"+pc.id,listGrant(pc,origin))
        else edit.remove("presence_list_"+pc.id)
        edit.apply()
    }

    fun setRefreshEnabled(pc:Computer,enabled:Boolean){
        val origin=directory(pc)
        require(origin.isNotBlank() && pc==selected && pc in computers)
        val edit=prefs.edit()
        if(enabled) edit.putString("presence_refresh_"+pc.id,origin)
        else edit.remove("presence_refresh_"+pc.id)
        edit.apply()
    }
    fun key(){
        val id=selected?.id?:return
        viewModelScope.launch{
            val line=withContext(Dispatchers.IO){runCatching{PhoneKey.get(id,true).publicLine()}.getOrNull()}
            if(selected?.id==id){
                if(line==null)status="手机密钥库暂不可用"
                else {publicLine=line;hasKey=true}
            }
        }
    }
    fun approve(yes:Boolean) {
        val fingerprint=review?:return
        review=null
        if(yes) selected?.let{remember(it.copy(fingerprint=fingerprint))}
        status=if(yes)"身份已保存，请登录" else "未保存该身份"
    }
    private fun append(text:String){terminal=(terminal+text).takeLast(64000)}
    private fun completeFetch(data:ByteArray?) {
        val current=fetching ?: return
        fetching=null
        fetchTimer?.cancel()
        fetchTimer=null
        current.answer(data)
    }
    // Only a user-triggered download. Never forward result bytes to the terminal or chat.
    fun fetchReport(report:HostedReport, onResult:(ByteArray?)->Unit):Boolean {
        if(!ready || !hosted || !connected || awaiting || ending || fetching!=null ||
            this.report!=report || wire?.report!=report || active==null)return false
        val fetch=Fetch(report,onResult)
        fetching=fetch
        fetchTimer=viewModelScope.launch {
            delay(20_000)
            if(fetching===fetch)completeFetch(null)
        }
        write(report.request())
        return true
    }
    fun saveReport(target:HostedReport) {
        if(savingReport || report!=target)return
        savingReport=true
        reportReceipt=""
        val client=active
        val sent=fetchReport(target) { data ->
            if(data==null) {
                savingReport=false
                if(report==target)reportReceipt="未收到完整答复，请重试"
            } else viewModelScope.launch {
                try {
                    val saved=withContext(Dispatchers.IO) {
                        HostedReportDownload.save(getApplication<Application>().contentResolver,target,data)
                    }
                    if(active===client && report==target)reportReceipt="已核验 · 下载/胖嘟/"+saved.name
                } catch(cancel:CancellationException) { throw cancel }
                catch (_:Exception) {
                    if(active===client && report==target)reportReceipt="未能保存，请检查下载目录和剩余空间"
                } finally {
                    data.fill(0)
                    savingReport=false
                }
            }
        }
        if(!sent){savingReport=false;reportReceipt="当前答复无法取回，请核对连接"}
    }
    private fun refreshAgent() {
        attachedGrant = wire?.instance
        permission=wire?.pending
        events=wire?.events.orEmpty()
        awaiting=wire?.busy==true
        ready=connected && !viewing && !desktop && (wire==null || wire?.ready==true)
        val updatedReport=wire?.report?.takeIf { hosted && connected && ready && !awaiting }
        if(updatedReport!=report)reportReceipt=""
        report=updatedReport
        if(fetching!=null && fetching?.target!=report)completeFetch(null)
        if (!connected) {
            console = null
            activeVisit = null
            pendingDirectory = null
        } else if (ready && wire != null) {
            pendingDirectory?.let { dir ->
                val pcId = selected?.id ?: return@let
                val spec = mode ?: return@let
                pendingDirectory = null
                agentHistory = visits.record(pcId, spec, hosted, dir, wire?.instance, slot).filter { it.slot==slot }
                activeVisit = agentHistory.first().id
                stagedVisit = null
            }
        }
        if(requestId!=null && !awaiting){
            PcRequests.finish(requestId!!,wire?.completed==true,wire?.reply.orEmpty(),shareReply,slot)
            requestId=null
            shareReply=false
        }
    }
    fun decideProposal(accept:Boolean,share:Boolean=false){
        val item=proposal?:return
        if(item.slot!=slot)return
        if(!accept){PcRequests.reject(item.id,slot);proposal=null;return}
        if(!ready || awaiting || mode!=item.agent || selected?.let{item.matches(it)}!=true)return
        proposal=null
        if(PcRequests.claim(item.id,slot)!==item){status="任务已过期或已撤回";return}
        shareReply=share
        requestId=item.id
        send(item.prompt)
    }
    fun connect(password:String,useKey:Boolean,agent:AgentSpec?,cwd:String,keep:Boolean=false,inspect:Boolean=false,request:PcRequest?=null,preview:Boolean=false,screen:Boolean=false,autoResume:Boolean=false){
        if(starting || active!=null)return
        ending=false
        val canAuto = useKey || selected?.isTunnel == true
        val resume = if(autoResume && keep && agent!=null && canAuto && !inspect && !preview && !screen &&
            request==null && selected?.fingerprint?.isNotEmpty()==true) HostedRecovery(slot) else null
        attempt(password,useKey,agent,cwd,keep,inspect,request,preview,screen,resume)
    }
    var projectReview by mutableStateOf<ProjectReview?>(null)
        private set
    private var reviewingClient: PcTerminal? = null
    fun leaveProjectReview() {
        if (reviewingClient == null || reviewingClient !== active) return
        // Close the temporary SSH session even if the workspace response has not arrived yet.
        disconnect()
        status = "已结束项目核对，请重新登录"
    }

    fun inspectWorkspace(password:String,useKey:Boolean,reviewNow:Boolean=false) {
        if(starting || active!=null)return
        val pc=selected ?: return
        if(pc.pairedPhone.isBlank() || pc.fingerprint.isBlank()){
            status="请先在电脑助手中配对手机"
            return
        }
        ending=false
        detectedWorkspace=null
        val resume = if(reviewNow && (useKey || pc.isTunnel) && form?.resume == true) HostedRecovery(slot) else null
        attempt(password,useKey,null,"",false,false,null,false,false,resume,workspaceOnly=true,reviewNow=reviewNow)
    }
    // Preserve the verified login choice for this form only, never a password.
    private fun confirmedLogin(useKey: Boolean) {
        if (useKey) hasKey = true
        preferKey = useKey
    }
    // A new Android process knows only the last grant tag. Ask the same authenticated
    // computer for its directory before attaching, without sending any task or credential over ACP.
    fun rejoin(pcId:String,visitId:String,password:String,useKey:Boolean,autoResume:Boolean=false) {
        val pc=selected ?: return
        if(starting || active!=null || pc.id!=pcId || pc.pairedPhone.isBlank() ||
            computers.none { it.sameSessionOwner(pc) })return
        val saved=visits.recent(pcId).singleOrNull { it.id==visitId && it.slot==slot && it.hosted &&
            HostedRejoin.valid(it.resumeTag) } ?: return
        ending=false
        attempt(password,useKey,saved.agent,"",true,false,null,false,false,
            if((useKey || pc.isTunnel) && autoResume) HostedRecovery(slot) else null,rejoin=saved)
    }
    private fun attempt(password:String,useKey:Boolean,agent:AgentSpec?,cwd:String,keep:Boolean,inspect:Boolean,request:PcRequest?,preview:Boolean,screen:Boolean,resume:HostedRecovery?,workspaceOnly:Boolean=false,rejoin:AgentVisit?=null,reviewNow:Boolean=false){
        val pc=selected?:return
        if(active!=null)return
        if((resume!=null && resume.slot!=slot) || (rejoin!=null && rejoin.slot!=slot))return
        if(slot==2 && (preview || screen || (!workspaceOnly && !inspect && (agent==null || !keep)))) {
            status="槽 2 仅连接电脑上的第二个托管智能体，请先在电脑开启槽 2。"
            return
        }
        if(agent?.hostedOnly == true && !keep){status="请先在电脑助手中启动该命令行工具的托管";return}
        if(screen&&(preview||request!=null||agent!=null||inspect||keep))return
        if(preview&&(request!=null||agent!=null||inspect||keep))return
        if(request!=null && (request.slot!=slot || !request.matches(pc) || request.agent!=agent || cwd!=request.dir ||
                keep!=(request.agent.hostedOnly || request.slot==2) || inspect || request !in PcRequests.pending(pc.id))){
            status="电脑信息已变化或任务已过期"
            return
        }
        val requirePairedAgent=workspaceOnly || (keep && agent!=null && !inspect)
        if((requirePairedAgent || pc.isTunnel) && pc.pairedPhone.isEmpty()){
            status=if(pc.isTunnel)"请先在电脑「直连与中继」生成免配置配对码，再用胖嘟扫码配对"
                else "请先在电脑助手选择「配对手机」，再用胖嘟扫码配对"
            return
        }
        if(!pc.isTunnel && pc.user.isBlank()){status="请先编辑电脑并填写 Windows 用户名";return}
        if(!pc.isTunnel && pc.fingerprint.isNotBlank() && !useKey && password.isEmpty()){status="请输入电脑的登录密码";return}
        if (!workspaceOnly && !inspect && (!requirePairedAgent || request != null)) discardMaterial()
        hosted=requirePairedAgent && !workspaceOnly
        val recovering=resume?.instance!=null || rejoin!=null
        var acp=agent?.takeIf{rejoin==null}?.let{AgentWire(cwd,it.takeIf{hosted},resume?.instance,slot)}
        var currentDir=cwd
        val init=runCatching{acp?.init()}.getOrElse{status="请填写电脑上的绝对工作目录";return}
        desktop=screen
        viewing=preview
        status=if(workspaceOnly)"正在读取电脑托管项目…" else if(recovering)"正在接回原会话…" else if(pc.isTunnel)"正在建立加密连接…" else "正在直连…"
        starting=true;mode=agent;terminal="";routeDescription=""
        if(!recovering)consoleDraft.value=""
        console=if(agent==null && !screen && !preview && !inspect && !workspaceOnly) TerminalBuffer(cols,rows) else null
        pendingDirectory = cwd.takeIf { agent != null && !inspect && !recovering }
        proposal=request
        val client=PcTerminal();active=client;wire=acp
        if (reviewNow) reviewingClient=client
        val secret=if(pc.isTunnel || useKey || pc.fingerprint.isEmpty())null else password.toByteArray()
        reading=viewModelScope.launch{
            var retryDelay:Long?=null
            try {
                val (address,initialStream)=withContext(Dispatchers.IO){
                    val key=if(!pc.isTunnel && useKey && pc.fingerprint.isNotEmpty())PhoneKey.get(pc.id) else null
                    val proof = if(pc.pairedPhone.isNotEmpty()) PairingKey.get(pc.id,false) else null
                    val address=PhoneLoginChoice.connect(client,getApplication<Application>(),pc,secret,key,proof=proof)
                    if(proof != null && !requirePairedAgent) PairingKey.exchange(client,pc,proof)
                    val src=when{
                        screen -> client.desktop()
                        preview -> client.preview()
                        inspect -> client.inventory()
                        workspaceOnly -> client.hostedWorkspace(slot)
                        agent==null -> client.shell(cols,rows)
                        else -> client.launch(agent,keep,slot)
                    }
                    if(requirePairedAgent) PairingKey.exchangeHosted(client,pc,checkNotNull(proof),src)
                    if(init!=null)client.write(init)
                    address to src
                }
                if(active!==client)return@launch
                var stream=initialStream
                if(rejoin!=null) {
                    val timeout=launch { delay(12_000); withContext(Dispatchers.IO){client.close()} }
                    val found=try {
                        withContext(Dispatchers.IO) {
                            client.write(HostedRejoin.request(rejoin))
                            val line=readBounded(stream.bufferedReader(),4096) ?: throw HostedRejoin.Unsupported()
                            HostedRejoin.match(rejoin,line)
                        }
                    } finally { timeout.cancel() }
                    if(active!==client || selected!=pc || ending)return@launch
                    currentDir=found.project.directory
                    check(found.project.slot==slot)
                    val resumedWire=AgentWire(currentDir,found.project.agent,found.instance,slot)
                    acp=resumedWire
                    wire=resumedWire
                    pendingDirectory=currentDir
                    val frames=resumedWire.init()
                    withContext(Dispatchers.IO) { client.write(frames) }
                    if(active!==client)return@launch
                }
                if(workspaceOnly) {
                    val timeout=launch { delay(12_000); withContext(Dispatchers.IO){client.close()} }
                    val found=try {
                        withContext(Dispatchers.IO) {
                            client.write(HostedWorkspace.REQUEST)
                            val line=readBounded(stream.bufferedReader(),4096) ?: error("无托管信息")
                            HostedWorkspace.parse(line,slot)
                        }
                    } finally { timeout.cancel() }
                    if(active!==client || selected!=pc || ending)return@launch
                    detectedWorkspace=found
                    form?.useWorkspace(found)
                    confirmedLogin(useKey)
                    workspaceRevision++
                    status="已填入电脑托管项目，请核对后接入"
                    if(!reviewNow)return@launch
                    withContext(Dispatchers.IO){client.finishProjectLookup()}
                    if(active!==client || selected!=pc || ending)return@launch
                    val clock = android.os.SystemClock::elapsedRealtime
                    val review = ProjectReview(pc, found, useKey, resume!=null, clock(), clock)
                    projectReview = review
                    status = "请核对电脑和项目"
                    val approved = try { review.approved() } finally {
                        if (projectReview === review) projectReview = null
                    }
                    if (active!==client || ending) return@launch
                    if (!approved || !review.matches(selected,computers,slot) || !client.connected) {
                        status = "本次登录已结束，接入需重新登录"
                        return@launch
                    }
                    // Same authenticated SSH transport, new exec channel and fresh application
                    // proof. A changed or missing project cannot fall back to another slot.
                    mode = found.agent
                    hosted = true
                    currentDir = found.directory
                    pendingDirectory = currentDir
                    val reviewed = AgentWire(currentDir, found.agent, slot=slot)
                    val frames = reviewed.init()
                    acp = reviewed
                    wire = reviewed
                    status = "正在核对手机授权并接入…"
                    stream = withContext(Dispatchers.IO) {
                        val channel = client.launch(found.agent,true,slot)
                        PairingKey.exchangeHosted(client,pc,PairingKey.get(pc.id,false),channel)
                        client.write(frames)
                        channel
                    }
                    if (active!==client || selected!=pc || ending) return@launch
                    reviewingClient = null
                }
                if(inspect){
                    val timeout=launch { delay(12_000); withContext(Dispatchers.IO){client.close()} }
                    val agents=try {
                        withContext(Dispatchers.IO) {
                            val row=readBounded(stream.bufferedReader(),16384)?:error("无工具清单")
                            installedAgents(row)
                        }
                    } finally { timeout.cancel() }
                    if(active===client){
                        confirmedLogin(useKey)
                        inventory=agents
                        PcRequests.installed(pc.id,agents.keys)
                        status=if(agents.isEmpty())"未发现已安装的智能体" else "电脑上有 "+agents.size+" 个智能体 · 登录状态需在电脑确认"
                    }
                    return@launch
                }
                // The terminal's parallel transfer must not prefer a rejected or unused key.
                if (selected?.sameSessionOwner(pc) == true && active === client) {
                    confirmedLogin(useKey)
                }
                starting=false;connected=true;refreshAgent()
                routeDescription=(client.routeKind?:routeLabel(address))+if(address==pc.altHost && pc.host!=pc.altHost)" · 备用地址" else ""
                status=if(recovering)"正在核对托管会话…" else address
                val bookmark=computers.firstOrNull { it.sameSessionOwner(pc) } ?: pc
                val update=bookmark.copy(lastConnected=System.currentTimeMillis(),lastRoute=address)
                selected=update
                save(listOf(update)+computers.filterNot{it.id==pc.id})
                if(screen){
                    val peer=DesktopWire()
                    displayWire=peer
                    status=peer.notice
                    readDesktop(stream,client,peer)
                    if(active===client)status=if(peer.ended)peer.notice else "桌面已断开，请在电脑上检查共享状态"
                    return@launch
                }
                if(preview){
                    val viewer=TerminalViewer(terminalPins[pc.id])
                    terminalPeer=viewer
                    status=viewer.notice
                    val heartbeat=launch(Dispatchers.IO){
                        while(isActive){
                            delay(3000)
                            // A blank transport frame is never delivered to the actual console.
                            if(runCatching{client.write("\n")}.isFailure)break
                        }
                    }
                    try {
                        withContext(Dispatchers.IO){
                            val input=stream.bufferedReader()
                            while(isActive&&!viewer.ended){
                                val row=readBounded(input)?:break
                                if(row.isBlank())continue
                                withContext(Dispatchers.Main) {
                                    if(active===client){
                                        viewer.accept(row,::append)
                                        if(viewer.connected) viewer.session?.let{ terminalPins[pc.id]=it }
                                        refreshTerminal(viewer)
                                    }
                                }
                            }
                        }
                    } finally { heartbeat.cancel() }
                    if(active===client)status=when {
                        viewer.ended -> viewer.notice
                        viewer.sending -> "输入未确认，请接回原终端核对。不会自动重发。"
                        viewer.session==null -> "无法打开托管终端，请更新并启动电脑连接助手"
                        else -> "已断开。可重新核对并接回电脑上运行的终端。"
                    }
                    return@launch
                }
                if(acp==null)readText(stream,client) else readAgent(stream,client,acp,resume,rejoin!=null)
                if(active===client && acp?.ready==true && acp.canRecover)
                    retryDelay=resume?.nextDelay(null,true)
                val issue = acp?.connectionIssue.orEmpty()
                if(active===client)status=when{
                    issue.isNotEmpty() -> issue
                    recovering && acp?.ready!=true -> "原托管会话未恢复，请在电脑确认后手动连接"
                    mode!=null && !acp!!.ready -> "工具未启动，请核对安装、登录和托管状态"
                    hosted -> "连接已结束，请在电脑确认会话状态"
                    else -> "会话已结束"
                }
            }catch(cancel:CancellationException){throw cancel}
            catch(e:Exception){
                if(active===client){
                    val issue = acp?.connectionIssue.orEmpty()
                    if(!ending && acp?.canRecover==true)retryDelay=resume?.nextDelay(e,acp.ready)
                    if(rejoin!=null && invalidatesHostedGrant(e))
                        agentHistory=visits.retire(pc.id,rejoin.id,slot).filter { it.slot==slot }
                    status=when {
                        issue.isNotEmpty() -> issue
                        e is HostedRejoin.Stale -> "上次托管已结束或已更换。未连接其他任务。"
                        e is HostedRejoin.Unsupported -> "未核对到原托管，请更新电脑助手或手动读取项目。"
                        rejoin!=null && e is HostedAgentUnavailable -> "未找到上次托管，请检查电脑助手是否仍在运行。"
                        e is HostedAgentUnavailable -> "请先在电脑助手的「智能体会话」里启动槽 $slot 的托管，再连接。"
                        e is PairingRejected -> e.hint
                        reviewNow && mode!=null -> "这次登录未能接入项目，请核对后重新登录"
                        workspaceOnly && e !is IdentityReview && client.connected -> "未读取到项目，请确认电脑已开启托管并更新助手，或手动填写"
                        inspect && e !is IdentityReview && client.connected -> "未收到工具清单，请在 Windows 连接助手的「连接检查」里准备手机连接"
                        else -> pcError(e)
                    }
                    if(issue.isEmpty() && useKey && e.message.orEmpty().contains("Auth fail",true)) {
                        preferKey=false
                        status="电脑未接受此密钥。请核对电脑授权，或关闭「使用手机密钥」后用密码登录。"
                    }
                    if(e is IdentityReview&&!e.changed)review=e.actual
                }
            }finally{
                secret?.fill(0)
                if (reviewingClient===client) reviewingClient=null
                if(active===client)clearTerminal()
                if(active===client)clearScreen()
                if(active===client){
                    connected=false;wire=null;proposal=null;report=null;completeFetch(null)
                    val recoveringAgent=mode
                    if(retryDelay!=null && !ending && resume!=null && recoveringAgent!=null && isActive){
                        starting=true;ready=false;permission=null;awaiting=false;events=emptyList()
                        status="连接中断，准备接回原会话 · ${resume.retries}/3"
                        val bookmark=selected
                        reading=viewModelScope.launch {
                            delay(requireNotNull(retryDelay))
                            if(active===client && selected==bookmark && !ending){
                                active=null
                                attempt("",true,recoveringAgent,currentDir,true,false,null,false,false,resume)
                            }
                        }
                    }else{
                        active=null;starting=false;refreshAgent()
                    }
                }
                withContext(NonCancellable+Dispatchers.IO){client.close()}
            }
        }
    }
    private suspend fun readText(stream:InputStream,client:PcTerminal)=withContext(Dispatchers.IO){
        val buf=CharArray(4096)
        val reader=stream.reader()
        while(isActive){
            val n=reader.read(buf)
            if(n<0)break
            // Drain a bounded burst before rendering. Never wait to fill the buffer on sparse input.
            var end=n
            while (end < buf.size && reader.ready()) {
                val more=reader.read(buf,end,buf.size-end)
                if(more<=0)break
                end+=more
            }
            val part=String(buf,0,end)
            withContext(Dispatchers.Main){if(active===client)terminal=console?.append(part).orEmpty()}
        }
    }
    private suspend fun readAgent(stream:InputStream,client:PcTerminal,agent:AgentWire,resume:HostedRecovery?,rejoined:Boolean)=withContext(Dispatchers.IO) {
        val reader=stream.bufferedReader()
        while(isActive){
            val line=readBounded(reader)?:break
            if(line.isBlank())continue
            val message=JSONObject(line)
            if(message.opt("pangdu")=="resultData") {
                val request=withContext(Dispatchers.Main) { fetching.takeIf { active===client && wire===agent } } ?: continue
                val result=request.target.decode(message)
                withContext(Dispatchers.Main) {
                    if(active===client && wire===agent && request===fetching)completeFetch(result)
                }
                continue
            }
            withContext(Dispatchers.Main){
                if(active===client){
                    val before=agent.ready
                    val reply=agent.receiveParsed(message,::append)
                    if(!before && agent.ready && resume!=null) {
                        resume.confirm(agent.instance,agent.slot)
                        status=when {
                            resume.instance==null -> "已连接 · 电脑助手需更新才能自动接回"
                            resume.retries>0 -> "已接回原会话 · 未重发任务"
                            else -> "已连接 · 断网后自动接回"
                        }
                    }
                    if(!before && agent.ready && rejoined)status="已接回上次托管 · 未重发任务"
                    if(reply.isNotEmpty())write(reply)
                    refreshAgent()
                }
            }
            if(agent.failed)break
        }
    }
    private suspend fun readDesktop(stream:InputStream,client:PcTerminal,peer:DesktopWire)=withContext(Dispatchers.IO){
        val input=DesktopLineReader(stream.reader())
        var since=0L
        var count=0L
        // The stream can block for seconds. The main-thread timer only wakes at frame deadlines.
        var expiresAt=0L
        fun expire(){
            desktopOffer?.let { resolveDesktopOffer(it, false) }
            control=false
            frameStalled=true
            status="画面暂未更新，已停止输入"
            displayStats=""
            since=0L
            count=0L
        }
        val watcher=launch(Dispatchers.Main){
            while(isActive && active===client && displayWire===peer){
                val left=expiresAt-android.os.SystemClock.elapsedRealtime()
                if(frameId>0 && !frameStalled && left<=0)expire()
                delay(if(left>0)left else DesktopWire.FRAME_TTL_MS)
            }
        }
        try {
        while(isActive && !peer.ended){
            val line=input.next()?:break
            if(line.isBlank())continue
            val arrival=android.os.SystemClock.elapsedRealtime()
            val frame=peer.receive(line)
            val decoded=frame?.let{
                val bounds=BitmapFactory.Options().apply{inJustDecodeBounds=true}
                BitmapFactory.decodeByteArray(it.jpeg,0,it.jpeg.size,bounds)
                check(bounds.outMimeType=="image/jpeg"&&bounds.outWidth==it.width&&bounds.outHeight==it.height)
                checkNotNull(BitmapFactory.decodeByteArray(it.jpeg,0,it.jpeg.size))
            }
            withContext(Dispatchers.Main){
                if(active===client&&displayWire===peer){
                    if(frame!=null&&decoded!=null){
                        image=decoded;frameId=frame.id
                        profileAvailable=peer.profiles
                        extendedInput=peer.inputV2
                        expiresAt=arrival+DesktopWire.FRAME_TTL_MS
                        val now=android.os.SystemClock.elapsedRealtime()
                        frameStalled=false
                        if(now>=expiresAt || !peer.isFresh(frame.id))expire()
                        else if(since==0L) {
                            since=now
                            displayStats="${frame.width} × ${frame.height}"
                        } else if(++count>0 && now-since>=1500L) {
                            val fps=1000.0*count/(now-since)
                            displayStats="${frame.width} × ${frame.height} · "+String.format(java.util.Locale.ROOT,"%.1f fps",fps)
                            since=now
                            count=0
                        }
                        write(peer.ack(frame.id,desktopProfile))
                    }
                    control=!frameStalled && peer.canInteract(frameId)
                    desktopOffer = if (control) peer.currentOffer() else null
                    status=when {
                        peer.ended -> peer.notice
                        frameStalled -> "画面暂未更新，已停止输入"
                        peer.control && !control -> "已授权，等待新画面"
                        else -> peer.notice
                    }
                }
            }
        }
        } finally { watcher.cancel() }
    }
    private fun readBounded(reader:BufferedReader,limit:Int=1048576):String? {
        val sb=StringBuilder()
        while(sb.length<=limit){
            val n=reader.read()
            if(n<0)return sb.toString().ifBlank{null}
            if(n==10)return sb.toString()
            sb.append(n.toChar())
        }
        error("消息超过上限")
    }
    fun resize(width:Int,height:Int){
        cols=width.coerceIn(20,400);rows=height.coerceIn(6,200)
        console?.let { it.resize(cols,rows);terminal=it.text }
        val c=active?:return
        if(ready&&mode==null)viewModelScope.launch(output){runCatching{c.resize(cols,rows)}}
    }
    fun terminalKey(key: TerminalKey) {
        val direct = console ?: return
        if (ready && connected && !desktop && !viewing && mode == null) write(direct.keyBytes(key))
    }
    fun send(text:String) {
        if(!ready||awaiting||proposal!=null||text.length>16000)return
        val msg=wire?.let{
            if(text.isBlank())return
            append("\n我 · "+text+"\n")
            it.prompt(text)
        }?: (text+"\r")
        write(msg);refreshAgent()
    }
    private var ending=false
    fun endHosted(){
        if(!hosted||!ready)return
        val command=wire?.endHosted()?:return
        activeVisit?.let { visit -> selected?.id?.let { agentHistory=visits.retire(it,visit,slot).filter { item -> item.slot==slot } } }
        ending=true
        refreshAgent()
        write(command)
        status="已请求结束，等待电脑确认"
    }
    fun stop(){
        if(viewing||desktop)return
        if(mode==null)write("\u0003") else if(awaiting)wire?.let{write(it.cancel());refreshAgent()}
    }
    fun decide(option:String?){wire?.let{if(it.pending!=null){write(it.answer(option));refreshAgent()}}}
    private fun write(message:String){
        val c=active?:return
        viewModelScope.launch{
            val failed=withContext(output){runCatching{c.write(message)}.isFailure}
            // A delayed write result must not cancel a pending reconnection or replay input.
            if(failed && active===c && connected && wire?.failed!=true){
                val issue = wire?.connectionIssue.orEmpty()
                disconnect()
                status=issue.ifBlank { "发送失败，请确认电脑上的任务状态后再连接" }
            }
        }
    }
    fun disconnect(){
        reviewingClient=null
        projectReview?.decide(false)
        projectReview=null
        discardMaterial()
        ending=true
        consoleDraft.value=""
        clearScreen()
        clearTerminal()
        val c=active
        active=null;connected=false;starting=false;wire=null;proposal=null;refreshAgent()
        reading?.cancel()
        if(c!=null){
            status="已断开"
            Thread({c.close()},"PangduSshClose").start()
        }
    }
    override fun onCleared(){disconnect();peerSlot?.peerSlot=null;peerSlot=null;output.close();super.onCleared()}
}
