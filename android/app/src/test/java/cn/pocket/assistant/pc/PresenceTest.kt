package cn.pocket.assistant.pc

import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64

class PresenceTest {
    companion object {
        private val keys by lazy { KeyPairGenerator.getInstance("RSA").apply{initialize(3072)}.generateKeyPair() }
        private val proof by lazy {PhoneProof(keys.public as RSAPublicKey,keys.private)}
        private const val ts=1800000000000L
        private const val v6="2606:4700:4700::1111"
        private const val host="fbf0d1a26739a2167cfa17720990eb46980d8b361d43820c46bba1ca0addc532"
    }
    private val nonce="b".repeat(32)
    private val pc=Computer(name="我的电脑",host="192.168.1.22",user="tester",lastRoute="192.168.1.22",
        fingerprint="SHA256:GIU4ybieeLjdOEuH/yYndvEe5hnX23ys7LuuE//Wdr0",pairedPhone=proof.id)
    private fun record(vararg addresses:String)=JSONObject().put("host",host).put("nonce",nonce)
        .put("seen",ts).put("port",22).put("addresses",JSONArray(addresses.toList()))
    private fun invalid(block:()->Unit){assertTrue(runCatching(block).isFailure)}
    @Test fun proofBoundToPairedBookmarkAndRequest(){
        assertEquals(host,Presence.hostId(pc))
        val data=proof.lookup(pc,ts,nonce)
        assertEquals(setOf("host","ts","nonce","signature","modulus"),data.keys().asSequence().toSet())
        assertTrue(Signature.getInstance("SHA256withRSA").run{
            initVerify(keys.public)
            update("pangdu-lookup-v1\n$host\n$ts\n$nonce".toByteArray())
            verify(Base64.getDecoder().decode(data.getString("signature")))
        })
        invalid{proof.lookup(pc.copy(pairedPhone=""),ts,nonce)}
        invalid{proof.lookup(pc.copy(pairedPhone="f".repeat(64)),ts,nonce)}
        invalid{proof.lookup(pc,ts,"wrong")}
    }
    @Test fun onlyHttpsOrigin(){
        assertEquals("https://example.test:9443",Presence.origin(" https://Example.test:9443/ "))
        listOf("https://localhost","https://x.localhost","https://127.0.0.1","https://box","https://relay.test:080",
            "http://example.test","https://user@example.test","https://example.test/a","https://example.test/..",
            "https://example.test?key=a","https://example.test#token","https://a..b","https://example.test:0")
            .forEach{invalid{Presence.origin(it)}}
    }
    @Test fun bindsResponseToOriginalComputerAndPrefersV6(){
        val reply=Presence.parse(pc,nonce,record("1.1.1.1",v6),ts)
        val next=checkNotNull(reply.propose(pc,ts))
        assertTrue(next.sameSessionOwner(pc))
        assertEquals(listOf(v6,"1.1.1.1"),next.directAddresses())
        assertEquals(pc.host,Presence.parse(pc,nonce,record(v6),ts).propose(pc,ts)?.altHost)
        assertNull(Presence.parse(pc,nonce,record(),ts).propose(pc,ts))
        assertNull(reply.propose(pc,ts+90_000))
        for((field,value) in listOf("seen" to ts-90_000,"seen" to ts+30_001,"host" to "f".repeat(64),
            "port" to 2022,"user" to "someone","nonce" to "9".repeat(32)))
            invalid { Presence.parse(pc,nonce,record().put(field,value),ts) }
    }
    @Test fun rejectsLocalOrAmbiguousDestinations(){
        for(bad in listOf("localhost","example.test","0.0.0.0","127.0.0.1","192.168.3.11","10.0.0.4","172.22.2.1",
            "100.64.0.1","169.254.1.1","203.0.113.2","::","::1","::ffff:7f00:1","fe80::1","fd01::4","ff02::1",
            "2001:db8::1","2002:7f00:0001::1","224.0.0.1","255.255.255.255","1.1.1.1:22"))
            invalid{Presence.parse(pc,nonce,record(bad),ts)}
        invalid{Presence.parse(pc,nonce,record("1.1.1.1","8.8.8.8"),ts)}
    }
    @Test fun queryChecksFreshReplyAndNeverSendsAccountOrCredentials()=runBlocking {
        var status=200
        val client=OkHttpClient.Builder().addInterceptor {chain ->
            val request=chain.request()
            check(request.url.toString()=="https://example.test/v1/presence/lookup")
            val data=Buffer().apply{request.body!!.writeTo(this)}.readUtf8()
            check(!data.contains("tester") && !data.contains(pc.fingerprint) && !data.contains(pc.host))
            val json=JSONObject(data)
            val body=record(v6).put("nonce",json.getString("nonce")).toString()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("test").code(status)
                .body(body.toResponseBody()).build()
        }.build()
        assertEquals(listOf(v6),Presence.query(pc,"https://example.test",proof,client){ts}?.routes)
        status=404
        assertNull(Presence.query(pc,"https://example.test",proof,client){ts})
        status=302
        assertTrue(runCatching{Presence.query(pc,"https://example.test",proof,client){ts}}.isFailure)
    }
}
