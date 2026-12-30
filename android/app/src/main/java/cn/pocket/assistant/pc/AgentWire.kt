package cn.pocket.assistant.pc

import org.json.JSONArray
import org.json.JSONObject

/** Direct commands are constants. Hosted CLI requests use the owner-selected program on Windows. */
internal enum class AgentSpec(val label:String,val command:String, val hostedOnly:Boolean=false) {
    CODEX_CLI("Codex CLI","codex",true), CLAUDE_CLI("Claude Code","claude",true),
    ANTIGRAVITY("Google · Antigravity","agy acp"),
    CODEX("Codex","codex-acp"), CLAUDE("Claude","claude-agent-acp"),
    GEMINI("Gemini","gemini --acp"), OPENCODE("OpenCode","opencode acp"),
    QWEN("Qwen Code","qwen --acp"), KIMI("Kimi","kimi acp"), QODER("Qoder","qodercli --acp")
}
internal data class AgentChoice(val id:String, val label:String, val kind:String)
internal fun installedAgents(row:String):Map<AgentSpec,String> {
    require(row.length<=16384)
    val list=JSONObject(row.removePrefix("\uFEFF")).getJSONArray("agents")
    require(list.length()<=128)
    return buildMap {
        for(i in 0 until list.length()){
            val item=list.getJSONObject(i)
            val agent=AgentSpec.entries.firstOrNull{it.name==item.optString("id")}?:continue
            put(agent,item.optString("version").takeIf{it.matches(Regex("[a-zA-Z0-9.\\-+_]{1,40}"))}.orEmpty())
        }
    }
}
internal data class AgentPermission(val rpcId:Any, val title:String, val choices:List<AgentChoice>)

/** Single-session ACP v1 peer. Advertise no local filesystem or terminal capability. */
internal class AgentWire(private val cwd:String, private val bridge:AgentSpec?=null, private val resumeInstance:String?=null,
                         val slot:Int=1) {
    init {
        requireAgentSlot(slot)
        require(slot == 1 || bridge != null) { "槽位 2 仅支持电脑托管智能体" }
    }
    var instance:String?=null
        private set
    private val timeline=linkedMapOf<String,AgentEvent>()
    var events:List<AgentEvent> = emptyList()
        private set
    private fun track(update:JSONObject){
        val id=update.optString("toolCallId").take(200).ifBlank{"local-"+java.util.UUID.randomUUID()}
        val old=timeline[id]
        val status=update.optString("status").takeIf{it in setOf("pending","in_progress","completed","failed")}?:old?.status?:"pending"
        val title=update.optString("title").take(180).ifBlank{old?.title?:"工具调用"}
        val blocks=update.optJSONArray("content")
        val diff=blocks?.let{list->(0 until list.length()).firstNotNullOfOrNull { i -> list.optJSONObject(i)?.takeIf{it.optString("type")=="diff"} }}
        timeline[id]=AgentEvent(id,title,status,diff?.optString("path")?.take(500)?:old?.path.orEmpty(),
            diff?.optString("oldText")?.take(4097)?:old?.before.orEmpty(),
            diff?.optString("newText")?.take(4097)?:old?.after.orEmpty())
        if(timeline.size>48)timeline.remove(timeline.keys.first())
        events=timeline.values.toList()
    }
    var report: HostedReport? = null
        private set
    private var reportProtocol=false
    private var restoredResult=false
    // The host's display history can span several prompts. Only the trailing current-turn
    // chunks of a running task belong in its optional chat reply.
    private var replayLeft = 0
    private var previousLeft = 0
    private var replayNotice: String? = null
    private var unscopedHistory = false
    private var initialized=false
    private var attached=false
    private var resumed=false
    private var cancelling=false
    var connectionIssue = ""
        private set
    // An explicit rejection is not a network interruption, even if the transport then closes.
    val canRecover get() = !failed && connectionIssue.isEmpty()
    var completed=false
        private set
    var reply=""
        private set
    var failed=false
        private set
    var ready=false
        private set
    private var sid=""
    private var counter=2
    var pending:AgentPermission?=null
        private set
    var busy=false
        private set
    private fun base()=JSONObject().put("jsonrpc","2.0")
    private fun request(method:String, params:JSONObject, id:Int?=null):String {
        val msg=base().put("method",method).put("params",params)
        if(id!=null)msg.put("id",id)
        return msg.toString()+"\n"
    }
    fun init():String {
        require(cwd.length in 1..500 && (cwd.startsWith('/') || Regex("^[A-Za-z]:[\\\\/]").containsMatchIn(cwd)) && cwd.none { it.isISOControl() }) { "请填写完整工作目录" }
        require(resumeInstance == null || (bridge != null && validInstance(resumeInstance)))
        val intro=bridge?.let { JSONObject().put("pangdu","attach").put("agent",it.name).put("cwd",cwd).put("resultV1",true)
            .apply { if (resumeInstance != null) put("resumeInstance", resumeInstance) }.toString()+"\n" }.orEmpty()
        return intro+request("initialize",JSONObject().put("protocolVersion",1).put("clientCapabilities",JSONObject()),1)
    }
    fun prompt(text:String):String {
        require(ready && !busy && text.isNotBlank() && text.length<=16000)
        connectionIssue=""
        reply=""
        report=null
        restoredResult=false
        unscopedHistory=false
        completed=false
        busy=true
        return request("session/prompt",JSONObject().put("sessionId",sid).put("prompt",JSONArray().put(
            JSONObject().put("type","text").put("text",text))),++counter)
    }
    fun answer(choice:String?):String {
        val p=checkNotNull(pending)
        val outcome=JSONObject()
        if(choice==null)outcome.put("outcome","cancelled")
        else {
            require(p.choices.any{it.id==choice})
            outcome.put("outcome","selected").put("optionId",choice)
        }
        pending=null
        return base().put("id",p.rpcId).put("result",JSONObject().put("outcome",outcome)).toString()+"\n"
    }
    fun cancel():String {
        check(busy)
        if(cancelling)return ""
        cancelling=true
        return (if(pending!=null)answer(null) else "") + request("session/cancel",JSONObject().put("sessionId",sid))
    }
    fun endHosted():String {
        check(ready && attached)
        ready=false
        return (if(busy)cancel() else "")+JSONObject().put("pangdu","stop").toString()+"\n"
    }
    fun receive(line:String,display:(String)->Unit):String {
        require(line.length<=1048576)
        return receiveParsed(JSONObject(line),display)
    }

    private fun acpHint(code: Any?): String {
        val action = if (bridge == null) "再重新连接。" else "再重新开启槽 $slot 的托管。"
        return when (code) {
            "ACP_LOGIN_REQUIRED" -> if (bridge == AgentSpec.ANTIGRAVITY)
                "请在电脑上运行 agy login 登录，$action" else "请在电脑上登录该工具，$action"
            "ACP_INIT_FAILED" -> "智能体初始化失败。请在电脑上检查工具安装和登录状态，$action"
            "ACP_SESSION_FAILED" -> "智能体会话创建失败。请在电脑上检查登录状态和工作目录，$action"
            else -> "智能体暂不可用。请在电脑上检查登录状态和工作目录，$action"
        }
    }

    private fun startupHint(code: Any?): String {
        val state = when {
            ready -> ""
            resumeInstance != null -> "未接回原会话，未重发任务。"
            else -> "未发起任务。"
        }
        return state + acpHint(code)
    }

    private fun errorHint(code: Any?) = when (code) {
        "CLI_LOGIN_REQUIRED" -> "请在电脑上登录该工具，确认可用后再发起任务。"
        "CLI_SHELL_REQUIRED" -> "请在电脑上安装 Git for Windows 或 PowerShell 7，然后重新打开连接助手。"
        "CLI_UNAVAILABLE" -> "电脑工具暂不可用，请在电脑助手核对程序版本和项目目录。"
        "ACP_LOGIN_REQUIRED", "ACP_UNAVAILABLE" -> acpHint(code)
        else -> "请求未完成，请检查电脑端登录和工作目录。"
    }

    private fun readReplay(message: JSONObject, resumed: Boolean, running: Boolean, id: Int): Boolean {
        if (!message.has("replayCount") && !message.has("previousCount") && !message.has("outcome")) {
            // Legacy assistants have no boundary between earlier replies and a running turn.
            // Keep their transcript visible without forwarding a mixed transcript to chat.
            unscopedHistory = resumed && running && id > 3
            restoredResult = resumed && !running && id >= 3
            return true
        }
        if (!resumed || !reportProtocol || message.opt("resumed") != true ||
            message.opt("busy") != running || message.opt("promptId") != id) return false
        val total = message.opt("replayCount") as? Int ?: return false
        val earlier = message.opt("previousCount") as? Int ?: return false
        val outcome = message.opt("outcome") as? String ?: return false
        if (total !in 0..100 || earlier !in 0..total || (outcome == "busy") != running ||
            (outcome == "idle") != (id == 2) || (id == 2 && total != 0)) return false
        replayLeft = total
        previousLeft = earlier
        restoredResult = outcome == "completed"
        replayNotice = when (outcome) {
            "idle", "busy", "completed" -> null
            "cancelled" -> "上次任务已取消。"
            else -> errorHint(outcome)
        }
        return true
    }

    private fun beginReplay(display: (String) -> Unit) {
        if (!attached || sid.isBlank()) return
        display(if(resumed)"已恢复电脑上的会话\n" else "已接入电脑托管会话\n")
        finishReplay(display)
    }

    private fun finishReplay(display: (String) -> Unit) {
        if (replayLeft != 0 || sid.isBlank()) return
        replayNotice?.let { display("\n$it\n") }
        replayNotice = null
        ready = true
    }

    private fun invalidReplay(display: (String) -> Unit) =
        reject("电脑返回的会话回放信息不一致，请核对连接助手版本后再接回。", display)

    private fun reject(hint: String, display: (String) -> Unit): String {
        failed = true
        ready = false
        busy = false
        cancelling = false
        completed = false
        instance = null
        pending = null
        report = null
        reply = ""
        connectionIssue = hint
        display(connectionIssue + "\n")
        return ""
    }

    fun receiveParsed(message: JSONObject, display:(String)->Unit):String {
        if(failed)return ""
        if(bridge!=null && message.has("pangdu")){
            when(message.optString("pangdu")){
                "attached" -> {
                    check(initialized && !attached)
                    if (message.agentSlot() != slot) {
                        return reject("电脑未确认所选托管槽位，已停止连接。请核对电脑助手版本和托管设置。", display)
                    }
                    val actual = (message.opt("instance") as? String)?.takeIf(::validInstance)
                    if (resumeInstance != null && (resumeInstance != actual || message.opt("resumed") != true)) {
                        return reject("原托管会话未恢复，请在电脑确认后手动连接", display)
                    }
                    val id=message.getInt("promptId")
                    val running=message.getBoolean("busy")
                    resumed=message.getBoolean("resumed")
                    require(id in (if(running)3 else 2)..1_000_000_000)
                    reportProtocol=message.opt("resultV1")==true && actual!=null
                    if (!readReplay(message, resumed, running, id)) return invalidReplay(display)
                    instance = actual
                    counter=id
                    busy=running
                    attached=true
                    beginReplay(display)
                }
                "result" -> if(reportProtocol && attached && ready && !busy && (completed || restoredResult)){
                    if(report==null)report=HostedReport.from(message,instance,counter)
                }
                "resultUnavailable" -> report=null
                "error" -> {
                    val hint = when (val code = message.opt("code")) {
                        "ACP_LOGIN_REQUIRED", "ACP_INIT_FAILED", "ACP_SESSION_FAILED" -> startupHint(code)
                        "NOT_READY" -> "请先在电脑助手的「智能体会话」里启动托管。"
                        "MISMATCH" -> "工具、目录或会话不匹配，请与电脑上的托管设置核对。"
                        else -> "电脑未接受请求，请核对工作目录和托管授权。"
                    }
                    return reject(hint, display)
                }
            }
            return ""
        }
        if(message.optString("jsonrpc")!="2.0")return ""
        val method=message.optString("method")
        val params=message.optJSONObject("params")
        if(method.isNotEmpty()) {
            val own=sid.isNotBlank() && params?.optString("sessionId")==sid
            if(own && method=="session/update" && !message.has("id") && (bridge==null || attached)) {
                val update=params!!.getJSONObject("update")
                when(update.optString("sessionUpdate")){
                    "agent_message_chunk" -> {
                        val content = update.optJSONObject("content")
                        val chunk = content?.takeIf { it.opt("type") == "text" }?.opt("text") as? String
                        if (chunk != null) {
                            if (busy && !cancelling && previousLeft == 0 && !unscopedHistory && reply.length < 4000)
                                reply += chunk.take(4000 - reply.length)
                            display(chunk)
                        }
                        // Non-text ACP chunks also occupy one slot in the host's replay queue.
                        if (replayLeft > 0) {
                            if (previousLeft > 0) previousLeft--
                            replayLeft--
                            finishReplay(display)
                        }
                    }
                    "tool_call","tool_call_update" -> {
                        track(update)
                        if(update.has("toolCallId"))return ""
                        if(update.has("title"))display("\n工具 · "+update.optString("title").take(240)+"\n")
                        val content=update.optJSONArray("content")
                        if(content!=null)for(i in 0 until content.length()) {
                            val block=content.optJSONObject(i)?:continue
                            if(block.optString("type")=="diff")display("\n"+block.optString("path").take(500)+"\n− "+block.optString("oldText").take(2500)+"\n+ "+block.optString("newText").take(2500)+"\n")
                        }
                    }
                }
                return ""
            }
            if(!message.has("id"))return ""
            if(own && busy && cancelling && method=="session/request_permission")
                return base().put("id",message.get("id")).put("result",JSONObject().put("outcome",JSONObject().put("outcome","cancelled"))).toString()+"\n"
            if(own && ready && busy && method=="session/request_permission" && pending==null) {
                val options=params!!.getJSONArray("options")
                val choices=(0 until options.length()).mapNotNull{index->
                    val o=options.getJSONObject(index)
                    if(o.optString("kind") !in setOf("allow_once","reject_once"))null
                    else AgentChoice(o.getString("optionId"),o.getString("name").take(100),o.getString("kind"))
                }
                pending=AgentPermission(message.get("id"),params.getJSONObject("toolCall").optString("title").take(400),choices)
                return ""
            }
            return base().put("id",message.get("id")).put("error",JSONObject().put("code",-32601).put("message","Unavailable")).toString()+"\n"
        }
        val expected=when{!initialized->1;sid.isEmpty()->2;busy->counter;else->return ""}
        if(message.opt("id")!=expected)return ""
        if (expected == counter && busy && replayLeft > 0) return invalidReplay(display)
        if(message.has("error")){
            val error = message.optJSONObject("error")
            // Direct ACP uses the numeric authentication code. The host sends fixed tokens only.
            val code = if (error?.opt("code") == -32000) "ACP_LOGIN_REQUIRED" else error?.opt("message")
            if (!ready) {
                val reason = when {
                    code == "ACP_LOGIN_REQUIRED" -> code
                    expected == 1 -> "ACP_INIT_FAILED"
                    else -> "ACP_SESSION_FAILED"
                }
                return reject(startupHint(reason), display)
            }
            cancelling=false
            busy=false
            pending=null
            reply=""
            val hint = errorHint(code)
            if (code == "ACP_LOGIN_REQUIRED" || code == "ACP_UNAVAILABLE") connectionIssue = hint
            display("\n$hint\n")
            return ""
        }
        val result=message.optJSONObject("result")?:return ""
        when(expected){
            1 -> if(!ready && sid.isEmpty()){
                require(result.optInt("protocolVersion")==1)
                initialized=true
                return request("session/new",JSONObject().put("cwd",cwd).put("mcpServers",JSONArray()),2)
            }
            2 -> if(!ready){
                sid=result.getString("sessionId")
                require(sid.isNotBlank())
                if (bridge == null) {
                    ready = true
                    display("智能体已就绪\n")
                } else beginReplay(display)
            }
            counter -> if(busy){
                completed=!cancelling && result.optString("stopReason")=="end_turn"
                busy=false;pending=null;cancelling=false
                display(if(completed)"\n" else "\n任务已停止或未完成\n")
            }
        }
        return ""
    }
}
