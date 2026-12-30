package cn.pocket.assistant.pc

import org.json.JSONObject
import java.io.InputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/** Single offer, explicit acceptance, exactly size bytes, SHA-256, final commit receipt. */
internal data class TransferOffer(val name:String,val size:Int) {
    init {
        require(size in 0..MAX)
        require(name.length in 1..120 && name==name.trim() && !name.startsWith('.') && !name.endsWith('.'))
        require(name.none{it.isISOControl() || it in "\\/:*?\"<>|" || it.category==CharCategory.FORMAT ||
            it=='\u2028' || it=='\u2029'})
        require(!Regex("(?i)(con|prn|aux|nul|com[0-9]|lpt[0-9])").matches(name.substringBefore('.').trim()))
    }
    fun header()=JSONObject().put("name",name).put("size",size).toString()+"\n"
    companion object {
        const val MAX=16*1024*1024
        fun parse(line:String):TransferOffer {
            val json=JSONObject(line)
            require(json.length()==2)
            return TransferOffer(json.get("name") as String,json.get("size") as Int)
        }
    }
}

internal class TransferWire(
    private val input:InputStream,
    private val write:(String)->Unit,
    private val binary:(ByteArray,Int,Int)->Unit,
    private val active:()->Boolean,
    private val progress:(Int)->Unit
) {
    var onPosition: ((Long) -> Unit)? = null

    private fun transferred(position: Int, total: Int) {
        onPosition?.invoke(position.toLong())
        // Reserve 100% for the verified save receipt, including in compatibility mode.
        progress(minOf(99, position * 100 / total))
    }

    private fun checkActive(){check(active())}
    private fun line():String {
        val buffer=ByteArrayOutputStream()
        while(buffer.size()<1024){
            checkActive()
            val b=input.read()
            if(b==10)return buffer.toString("UTF-8")
            require(b>=0)
            buffer.write(b)
        }
        error("消息过长")
    }
    private fun digest(bytes:ByteArray)=bytes.joinToString(""){"%02x".format(it)}
    fun send(offer:TransferOffer,source:InputStream){
        checkActive()
        write(offer.header())
        require(line()=="ACCEPT")
        onPosition?.invoke(0L)
        val block=ByteArray(32768)
        var sent=0
        val sha=MessageDigest.getInstance("SHA-256")
        while(sent<offer.size) {
            checkActive()
            val n=source.read(block,0,minOf(block.size,offer.size-sent))
            require(n>0)
            checkActive()
            binary(block,0,n)
            sha.update(block,0,n)
            sent+=n
            transferred(sent, offer.size)
        }
        checkActive()
        require(source.read()==-1)
        val hash=digest(sha.digest())
        write(hash+"\n")
        require(line()=="SAVED $hash")
        progress(100)
    }
    fun request():TransferOffer {
        checkActive()
        write("REQUEST\n")
        return TransferOffer.parse(line())
    }
    fun receive(offer:TransferOffer,save:(ByteArray)->Unit){
        checkActive()
        write("ACCEPT\n")
        onPosition?.invoke(0L)
        val bytes=ByteArray(offer.size)
        var count=0
        try {
            while(count<bytes.size) {
                checkActive()
                val n=input.read(bytes,count,minOf(bytes.size-count,32768))
                require(n>0)
                count+=n
                transferred(count, offer.size)
            }
            val hash=digest(MessageDigest.getInstance("SHA-256").digest(bytes))
            if (hash != line()) throw TransferIntegrityException("received SHA-256 mismatch")
            checkActive()
            save(bytes)
            checkActive()
            write("SAVED $hash\n")
            progress(100)
        } finally { bytes.fill(0) }
    }
}
