package cn.pocket.assistant.pc

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

/** The directory only suggests routes for an already paired bookmark.
 * No password, SSH private key, display name or numeric device code goes to it. */
internal object Presence {
    private val http by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(8, TimeUnit.SECONDS).build()
    }
    fun origin(raw:String):String {
        val value=raw.trim()
        require(value.length<=268 && Regex("https://[a-zA-Z0-9.-]+(:[1-9][0-9]{0,4})?/?").matches(value))
        val url=value.toHttpUrl()
        require('.' in url.host && !url.host.endsWith(".localhost") &&
            url.host.substringAfterLast('.').firstOrNull()?.isLetter()==true)
        require(url.host.length<=253 && url.host.split('.').all {
            it.length in 1..63 && it.first()!='-' && it.last()!='-'
        })
        return url.toString().removeSuffix("/")
    }
    fun hostId(pc:Computer):String {
        require(pc.pairedPhone.isNotEmpty() && pc.fingerprint.isNotEmpty())
        return MessageDigest.getInstance("SHA-256").digest(pc.fingerprint.toByteArray(Charsets.US_ASCII))
            .joinToString("") { "%02x".format(it) }
    }
    private fun isPublic(value:String):Boolean {
        // Parse literals only. A directory cannot point the client at arbitrary local services or DNS.
        if(':' in value) {
            if(!value.matches(Regex("[a-fA-F0-9:]{2,39}")))return false
            val ip=runCatching{InetAddress.getByName(value)}.getOrNull() as? Inet6Address ?: return false
            val b=ip.address.map{it.toInt() and 255}
            return b[0] in 0x20..0x3f && !(b[0]==0x20 && (b[1]==2 ||
                (b[1]==1 && (b[2]<=1 || (b[2]==13 && b[3]==184))))) &&
                !(b[0]==0x3f && b[1]==0xff && b[2]<16)
        }
        val parts=value.split('.')
        if(parts.size!=4 || parts.any{!it.matches(Regex("0|[1-9][0-9]{0,2}")) || it.toInt()>255})return false
        val (a,b,c)=parts.map{it.toInt()}
        return a in 1..223 && a!=10 && a!=127 && !(a==100 && b in 64..127) &&
            !(a==169 && b==254) && !(a==172 && b in 16..31) &&
            !(a==192 && (b==168 || (b==0 && (c==0 || c==2)) || (b==88 && c==99))) &&
            !(a==198 && (b in 18..19 || (b==51 && c==100))) && !(a==203 && b==0 && c==113)
    }

    class Record internal constructor(val seen:Long,val routes:List<String>,private val owner:Computer) {
        fun valid(now:Long)=seen>0L && seen>now-90_000L && seen<=now+30_000L
        fun propose(pc:Computer,now:Long):Computer? {
            if(!valid(now) || routes.isEmpty() || !owner.sameSessionOwner(pc) || pc.pairedPhone.isEmpty())return null
            val first=routes.first()
            val second=routes.getOrNull(1) ?: listOf(pc.host,pc.altHost).firstOrNull{it!=first}.orEmpty()
            return pc.copy(host=first,altHost=second,lastRoute="").checked()
        }
    }
    fun parse(pc:Computer,nonce:String,json:JSONObject,now:Long):Record {
        require(json.keys().asSequence().toSet()==setOf("host","nonce","seen","port","addresses"))
        require(json.get("host")==hostId(pc.checked()) && json.get("nonce")==nonce && json.get("port")==pc.port)
        val seen=json.get("seen")
        require(seen is Long || seen is Int)
        val array=json.getJSONArray("addresses")
        require(array.length()<=2)
        val addresses=List(array.length()){array.get(it) as String}
        require(addresses.all(::isPublic) && addresses.distinctBy{':' in it}.size==addresses.size)
        return Record(json.getLong("seen"),addresses.sortedBy{':' !in it},pc).also{ require(it.valid(now)) }
    }

    suspend fun query(pc:Computer,base:String,proof:PhoneProof,client:OkHttpClient=http,
                      time:()->Long=System::currentTimeMillis):Record? {
        val nonce=ByteArray(16).also{SecureRandom().nextBytes(it)}.joinToString(""){"%02x".format(it)}
        val req=Request.Builder().url(origin(base)+"/v1/presence/lookup").post(
            proof.lookup(pc,time(),nonce).toString().toRequestBody("application/json".toMediaType())).build()
        return suspendCancellableCoroutine { cont ->
            val call=client.newCall(req)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object:Callback{
                override fun onFailure(call:Call,e:IOException){ cont.resumeWithException(e) }
                override fun onResponse(call:Call,response:Response){
                    val parsed=runCatching {
                        response.use {
                            if(it.code==404)return@use null
                            require(it.code==200)
                            val body=checkNotNull(it.body)
                            require(body.contentLength()<=2048 && !body.source().request(2049))
                            parse(pc,nonce,JSONObject(body.string()),time())
                        }
                    }
                    cont.resumeWith(parsed)
                }
            })
        }
    }
}
