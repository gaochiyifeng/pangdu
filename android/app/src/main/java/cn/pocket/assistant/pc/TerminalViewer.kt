package cn.pocket.assistant.pc

import org.json.JSONObject

/** Store only the stable session id between attempts. Grants and draft text never cross a disconnect. */
internal class TerminalViewer(private val expectedSession:String?=null) {
    private val identifier=Regex("[a-f0-9]{32}")
    private var peer:String?=null
    private var grant:String?=null
    private var seq=1
    var session:String?=null
        private set
    var pending=false
        private set
    var sending=false
        private set
    val writable get()=connected && grant!=null
    val canAsk get()=connected && session!=null && !pending && !writable
    private var challenged=false
    var connected=false
        private set
    var ended=false
        private set
    var notice="请在电脑上启动托管终端"
        private set

    private fun frame(type:String)=JSONObject().put("type",type).put("session",session).put("peer",peer)

    fun requestInput():String? {
        if(!canAsk)return null
        pending=true
        notice="请在电脑上选择「允许手机输入」"
        return frame("request-input").toString()+"\n"
    }

    fun line(text:String):String? {
        if(!writable || sending || !validLine(text))return null
        val data=frame("line").put("grant",grant).put("seq",seq).put("text",text)
        sending=true
        notice="正在等待电脑确认输入"
        return data.toString()+"\n"
    }

    private fun dropInput() {
        pending=false
        sending=false
        grant=null
        seq=1
    }
    fun close() {
        dropInput()
        connected=false
        ended=true
        peer=null
    }

    private fun matches(json:JSONObject):Boolean {
        return if(session==null) !json.has("session") && !json.has("peer")
            else json.opt("session")==session && json.opt("peer")==peer
    }

    fun accept(frame:String,show:(String)->Unit) {
        if(frame.isBlank()||ended)return
        require(frame.length<=1_048_576)
        val json=JSONObject(frame.removePrefix("\uFEFF"))
        when(json.getString("type")){
            "confirm" -> {
                require(!challenged&&!connected)
                val code=json.get("code") as? String?:error("核对码无效")
                require(code.matches(Regex("[0-9]{6}")))
                if(json.has("session") || json.has("peer")){
                    session=(json.get("session") as String).also{require(identifier.matches(it))}
                    peer=(json.get("peer") as String).also{require(identifier.matches(it))}
                }
                if(expectedSession!=null && expectedSession!=session){
                    close()
                    notice="原终端已结束或更换。若要连接新终端，请先放弃接回。"
                    return
                }
                challenged=true
                notice="核对码 $code · 请在电脑上核对并允许查看"+(session?.let{" · 终端 "+it.take(8)}?:"")
            }
            "attached" -> {
                require(challenged&&!connected&&matches(json))
                connected=true
                notice=when{
                    session==null -> "正在只读查看"
                    expectedSession!=null -> "已接回原终端 · 只读 · 未重发输入"
                    else -> "已连接托管终端 · 只读"
                }
            }
            "input-granted" -> {
                require(connected && pending && matches(json))
                grant=(json.get("grant") as String).also{require(identifier.matches(it))}
                pending=false
                notice="电脑已允许输入 · 发送时自动回车"
            }
            "readonly" -> {
                require(connected && matches(json) && (pending || writable))
                notice=if(sending)"已恢复只读 · 请核对上次输入结果" else "电脑未授权或已撤销输入 · 只读"
                dropInput()
            }
            "ack" -> {
                require(writable && sending && matches(json) && json.opt("seq")==seq)
                seq++
                sending=false
                notice="已写入终端 · 请查看执行结果"
            }
            "output" -> {
                require(connected)
                show(json.getString("text"))
            }
            "error" -> {
                close()
                notice=when(json.optString("code")){
                    "REVOKED" -> "电脑已停止分享"
                    "DENIED" -> "电脑未允许查看"
                    "TIMEOUT" -> "确认已超时，请重新连接"
                    else -> "请先在电脑连接助手中启动托管终端"
                }
            }
            else -> error("未知的终端消息")
        }
    }
    companion object {
        fun validLine(text:String):Boolean = text.length<=4096 && text.none {
            it.isISOControl() || it=='\u2028' || it=='\u2029' || it.category==CharCategory.FORMAT
        } && text.toByteArray().toString(Charsets.UTF_8)==text
    }
}
