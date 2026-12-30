package cn.pocket.assistant.pc

import org.json.JSONObject
import java.util.Base64
import kotlin.math.roundToInt

internal data class DesktopFrame(val id:Int,val width:Int,val height:Int,val jpeg:ByteArray)
// Identity matters: consent for a previous offer must never apply to a replacement.
internal class DesktopTextOffer(val text: String, val at: Long)
internal fun validDesktopText(value: String): Boolean =
    value.length in 1..256 && value.none {
        it.isISOControl() || it in '\u2028'..'\u202e' || it in '\u2066'..'\u2069'
    } && Charsets.UTF_8.newEncoder().canEncode(value)

internal data class DesktopViewport(val width:Float,val height:Float,val left:Float,val top:Float) {
    fun pointer(x:Float,y:Float):Pair<Int,Int>? {
        if(x !in left..left+width || y !in top..top+height || width<=0 || height<=0)return null
        return ((x-left)*10000/width).roundToInt() to ((y-top)*10000/height).roundToInt()
    }
    companion object {
        fun fit(w:Int,h:Int,screenW:Int,screenH:Int,zoom:Float,dx:Float,dy:Float):DesktopViewport {
            require(w>0&&h>0&&screenW>0&&screenH>0)
            val scale=minOf(w.toFloat()/screenW,h.toFloat()/screenH)*zoom.coerceIn(1f,5f)
            val a=screenW*scale
            val b=screenH*scale
            fun origin(center:Float,delta:Float)=if(center>=0f) center else center+delta.coerceIn(center,-center)
            return DesktopViewport(a,b,origin((w-a)/2,dx),origin((h-b)/2,dy))
        }
    }
}

internal enum class DisplayProfile(val code:String,val title:String) {
    AUTO("auto","自动"), ECO("eco","省流"), SMOOTH("smooth","流畅"), SHARP("sharp","高清")
}

/** A fresh instance per SSH channel. The desktop app alone can grant or revoke control. */
internal class DesktopWire(private val clockMs:()->Long = { System.nanoTime()/1_000_000L }) {
    companion object {
        // Windows also checks age from send time, including network transit.
        const val FRAME_TTL_MS=1_800L
    }
    private val inbound=Any()
    var profiles=false
        private set
    var inputV2=false
        private set
    var notice="请在电脑上开启桌面共享"
        private set
    private var challenge=false
    private var attached=false
    private var latest=0
    private var receivedAt=0L
    private var grantedAfter=0
    private var sharedText = false
    private var acknowledgedText = false
    private var offered: DesktopTextOffer? = null

    @Synchronized fun currentOffer(): DesktopTextOffer? {
        val candidate = offered ?: return null
        if (!canInteract(latest) || clockMs() - candidate.at !in 0L until 30_000L) {
            offered = null
            return null
        }
        return candidate
    }

    @Synchronized fun resolveOffer(candidate: DesktopTextOffer, accept: Boolean): String? {
        if (currentOffer() !== candidate) return null
        offered = null
        return if (accept) candidate.text else null
    }
    var control=false
        private set
    var ended=false
        private set
    @Synchronized fun isFresh(id:Int):Boolean =
        !ended && attached && id>0 && id==latest && clockMs()-receivedAt in 0L until FRAME_TTL_MS

    @Synchronized fun canInteract(id:Int):Boolean = control && id>grantedAfter && isFresh(id)

    // Serialize inbound frames without holding the UI's input lock during JSON and Base64 decoding.
    fun receive(row:String):DesktopFrame? = synchronized(inbound) {
        if(ended||row.isBlank())return@synchronized null
        require(row.length<=1_400_000)
        val arrival=clockMs()
        val data=JSONObject(row.removePrefix("\uFEFF"))
        val type=data.getString("type")
        if(type!="frame") {
            update(type,data)
            return@synchronized null
        }
        require(attached)
        val id=data.get("id") as Int
        val w=data.get("width") as Int
        val h=data.get("height") as Int
        require(id>latest&&w in 1..1920&&h in 1..1920&&w*h<=1920*1080)
        val bytes=Base64.getDecoder().decode(data.getString("jpeg"))
        require(bytes.size in 4..1_048_576 && bytes[0]==(-1).toByte() && bytes[1]==(-40).toByte())
        synchronized(this){
            if (!isFresh(latest)) offered = null
            latest=id
            receivedAt=arrival
        }
        DesktopFrame(id,w,h,bytes)
    }

    @Synchronized private fun update(type:String,data:JSONObject){
        when(type){
            "confirm" -> {
                require(!challenge&&!attached)
                val code=data.get("code") as String
                require(code.matches(Regex("\\d{6}")))
                challenge=true
                notice="请在电脑上核对 $code，再允许查看"
            }
            "attached" -> {
                require(challenge&&!attached&&data.get("control")==false)
                profiles=data.opt("profiles")==true
                inputV2=data.opt("inputV2")==true
                sharedText = data.opt("sharedText") == true
                attached=true
                notice="只读 · 操作需在电脑上允许"
            }
            "control" -> {
                require(attached)
                val enabled=data.get("enabled") as Boolean
                if(enabled&&!control)grantedAfter=latest
                control=enabled
                if (!enabled) offered = null
                notice=if(control)"可以操作 · 长按右键，双指缩放" else "只读 · 操作需在电脑上允许"
            }
            "sharedText" -> {
                require(attached && sharedText && acknowledgedText && data.length() == 2)
                val text = data.get("text") as String
                require(validDesktopText(text))
                // A delayed notice must not wake a read-only or stalled desktop.
                if (canInteract(latest) && currentOffer() == null) {
                    offered = DesktopTextOffer(text, clockMs())
                }
            }
            "error" -> {
                offered = null
                ended=true
                control=false
                notice=when(data.optString("code")){
                    "DENIED" -> "电脑未允许本次连接"
                    "REVOKED" -> "电脑已结束共享。如需查看新屏幕，请重新连接并核对新码"
                    "LOCKED" -> "电脑已锁定，连接已结束"
                    "TIMEOUT" -> "等待确认超时，请重新连接"
                    "INVALID" -> "请检查手机和电脑的连接助手版本"
                    else -> "请先在电脑的胖嘟连接助手开启桌面共享"
                }
            }
            else -> error("无法识别电脑消息")
        }
    }
    private fun message(type:String,id:Int)=JSONObject().put("type",type).put("id",id)
    @Synchronized fun ack(id:Int,profile:DisplayProfile=DisplayProfile.AUTO):String{
        require(!ended&&attached&&id==latest&&id>0)
        return message("ack",id).apply {
            if(profiles)put("profile",profile.code)
            if(sharedText) {
                put("sharedText", true)
                acknowledgedText = true
            }
        }.toString()+"\n"
    }
    @Synchronized fun gesture(id:Int,action:String,x:Int=0,y:Int=0,text:String=""):String?{
        if(!canInteract(id))return null
        val data=when(action){
            "tap","right","scrollUp","scrollDown","hover" -> {
                if(action=="hover"&&!inputV2)return null
                if(x !in 0..10000||y !in 0..10000)return null
                message("pointer",id).put("action",action).put("x",x).put("y",y)
            }
            "drag" -> {
                if(!inputV2 || x !in 0..10000 || y !in 0..10000 || text.length !in 3..11)return null
                val parts=text.split(',')
                if(parts.size!=2)return null
                val ex=parts[0].toIntOrNull() ?: return null
                val ey=parts[1].toIntOrNull() ?: return null
                if(ex !in 0..10000 || ey !in 0..10000 || x==ex && y==ey)return null
                message("drag",id).put("x",x).put("y",y).put("endX",ex).put("endY",ey)
            }
            "CTRL_A","CTRL_F","SHIFT_TAB" -> if(inputV2)message("key",id).put("key",action) else return null
            "text" -> {
                if(!validDesktopText(text))return null
                message("text",id).put("text",text)
            }
            "ENTER","ESC","TAB","BACKSPACE","LEFT","RIGHT","UP","DOWN" -> message("key",id).put("key",action)
            else -> return null
        }
        return data.toString()+"\n"
    }
}
