package cn.pocket.assistant.pc

import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.math.BigInteger
import java.util.Base64

/** Invitation secrets never enter a bookmark, intent extra, or saved Compose state. */
internal class PcInvite(val computer: Computer, val code: String = "") {
    companion object {
        fun parse(raw: String): PcInvite {
            require(raw.length in 1..2048)
            val json = JSONObject(raw)
            if (json.get("v") != 2) return PcInvite(Computer.decode(raw))
            val token = json.remove("pair") as? String ?: error("缺少一次性配对信息")
            require(token.matches(Regex("[0-9a-f]{32}")))
            val pc = Computer.decode(json.put("v", 1).toString())
            require(pc.fingerprint.isNotBlank() && (pc.isTunnel || pc.user.isNotBlank()))
            return PcInvite(pc, token)
        }
    }
}

/** Fixed UI text only. Never include remote output, credentials or invitation data. */
internal open class PairingRejected(val reason: Reason = Reason.INVALID_RECEIPT) : Exception() {
    enum class Reason(val hint: String) {
        NO_RESPONSE("SSH 已登录，手机助手未响应。请在电脑「连接检查」中查看「手机助手」，按提示点「准备助手」或「查看详情」，再点「刷新检查」。"),
        INCOMPATIBLE("手机助手的响应格式不符。请在电脑「连接检查」中核对登录目录中的助手，更新到同一版本后再试。"),
        INVITE_DENIED("配对请求未获批准，配对码也可能已过期。请在电脑「配对手机」中核对结果。"),
        DENIED("电脑拒绝了本机的配对验证。请在电脑「配对手机」中核对手机编号与授权，授权已撤销时请重新配对。"),
        INCOMPLETE_RECEIPT("未收到完整的配对回执。请先在电脑「配对手机」中核对结果，确认网络稳定后再试。"),
        INVALID_RECEIPT("配对回执格式异常，已停止连接。请在电脑「连接检查」中核对手机助手版本。"),
        WRONG_PHONE("电脑返回的手机编号不符，已停止连接。请先核对电脑的 SSH 指纹和已配对手机编号。"),
        MISSING_KEY("手机缺少原配对密钥。请先在电脑「配对手机」中核对并撤销旧授权，再移除对应书签并重新配对。"),
        KEY_UNAVAILABLE("手机配对密钥暂不可用。请解锁手机后重试，无需删除书签。"),
        LOCAL_MISMATCH("手机密钥与保存的配对编号不符，已停止连接。请在电脑「配对手机」中核对旧授权和手机编号。")
    }

    val hint: String get() = reason.hint
}
internal class HostedAgentUnavailable : Exception()

/** Only inside an already authenticated SSH transport, with its verified host key. */
internal class PhoneProof(pub: RSAPublicKey, private val key: PrivateKey) {
    private val modulus = pub.modulus.toByteArray().also {
        require(pub.modulus.bitLength() == 3072 && pub.publicExponent == BigInteger.valueOf(65537))
        require(it.size == 385 && it[0] == 0.toByte())
    }.copyOfRange(1, 385)
    val id = MessageDigest.getInstance("SHA-256").digest(modulus).joinToString("") { "%02x".format(it) }
    val modulusBase64: String get() = Base64.getEncoder().encodeToString(modulus)
    fun lookup(pc:Computer, ts:Long, nonce:String):JSONObject {
        require(pc.checked().pairedPhone==id && ts>0 && nonce.matches(Regex("[0-9a-f]{32}")))
        val host=Presence.hostId(pc)
        val signature=Signature.getInstance("SHA256withRSA").run {
            initSign(key)
            update("pangdu-lookup-v1\n$host\n$ts\n$nonce".toByteArray(Charsets.US_ASCII))
            sign()
        }
        val base64=Base64.getEncoder()
        return JSONObject().put("host",host).put("ts",ts).put("nonce",nonce)
            .put("modulus",base64.encodeToString(modulus)).put("signature",base64.encodeToString(signature))
    }

    fun relayConnect(hostId: String, ts: Long, nonce: String): JSONObject {
        require(hostId.matches(Regex("[0-9a-f]{64}")) && ts > 0 && nonce.matches(Regex("[0-9a-f]{32}")))
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(key)
            update("pangdu-relay-phone-v1\n$hostId\n$ts\n$nonce".toByteArray(Charsets.US_ASCII))
            sign()
        }
        val base64 = Base64.getEncoder()
        return JSONObject()
            .put("type", "connect")
            .put("hostId", hostId)
            .put("ts", ts)
            .put("nonce", nonce)
            .put("modulus", base64.encodeToString(modulus))
            .put("signature", base64.encodeToString(signature))
    }

    fun answer(challenge: String, code: String, host: String): String =
        answer(challenge, code, host, null)

    // The optional key is from the SSH-only alias. Never authorize the app proof key for shell use.
    fun answer(challenge: String, code: String, host: String, login: String?): String {
        require(challenge.matches(Regex("[0-9a-f]{32}")))
        require(code.isEmpty() || code.matches(Regex("[0-9a-f]{32}")))
        require(host.matches(Regex("SHA256:[A-Za-z0-9+/]{43}")))
        val request = if (login == null) "pangdu-phone-v1\n$challenge\n$code\n$host" else {
            require(code.isNotEmpty() && login.length == 544)
            val publicBlob = Base64.getDecoder().decode(login)
            require(publicBlob.size == 407 && Base64.getEncoder().encodeToString(publicBlob) == login)
            val header=byteArrayOf(0,0,0,7,115,115,104,45,114,115,97,0,0,0,3,1,0,1,0,0,1,-127,0)
            require(publicBlob.copyOfRange(0,23).contentEquals(header))
            require(publicBlob[23] < 0 && (publicBlob.last().toInt() and 1) == 1)
            require(!publicBlob.copyOfRange(23,407).contentEquals(modulus))
            "pangdu-login-v1\n$challenge\n$code\n$host\n$login"
        }
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(key)
            update(request.toByteArray(Charsets.UTF_8))
            sign()
        }
        val encode = Base64.getEncoder()
        return JSONObject().put("modulus", encode.encodeToString(modulus))
            .put("signature", encode.encodeToString(signature)).put("code",code).put("host",host)
            .apply { if (login != null) put("login",login) }.toString()
    }

    fun exchange(input:InputStream, write:(String)->Unit, pc:Computer, code:String) =
        exchange(input, write, pc, code, hosted = false)

    fun exchange(input: InputStream, write: (String) -> Unit, pc: Computer, code: String, hosted: Boolean, login: String? = null) {
        require(login == null || !hosted && code.isNotEmpty())
        if ((code.isEmpty() || pc.pairedPhone.isNotEmpty()) && pc.pairedPhone != id)
            throw PairingRejected(PairingRejected.Reason.LOCAL_MISMATCH)
        fun line(max: Int, receipt: Boolean): String {
            val missing = if (receipt) PairingRejected.Reason.INCOMPLETE_RECEIPT else PairingRejected.Reason.NO_RESPONSE
            val invalid = if (receipt) PairingRejected.Reason.INVALID_RECEIPT else PairingRejected.Reason.INCOMPATIBLE
            val result = StringBuilder()
            var cr = false
            while (true) {
                val c = try { input.read() } catch (_: IOException) { throw PairingRejected(missing) }
                when {
                    c < 0 -> throw PairingRejected(missing)
                    c == 10 -> return result.toString()
                    cr -> throw PairingRejected(invalid)
                    c == 13 -> cr = true
                    c !in 32..126 || result.length >= max -> throw PairingRejected(invalid)
                    else -> result.append(c.toChar())
                }
            }
        }
        // The forwarder can report an absent desktop host before any pairing data is sent.
        val challenge = line(if (hosted) 128 else 32, receipt = false)
        if (hosted && challenge.startsWith("{")) {
            val error = runCatching { JSONObject(challenge) }.getOrNull()
            if (error?.optString("pangdu") == "error" && error.optString("code") == "NOT_READY")
                throw HostedAgentUnavailable()
        }
        if (challenge.isEmpty()) throw PairingRejected(PairingRejected.Reason.NO_RESPONSE)
        if (!challenge.matches(Regex("[0-9a-f]{32}"))) throw PairingRejected(PairingRejected.Reason.INCOMPATIBLE)
        try {
            write(answer(challenge,code,pc.fingerprint,login) + "\n")
        } catch (_: GeneralSecurityException) {
            throw PairingRejected(PairingRejected.Reason.KEY_UNAVAILABLE)
        } catch (_: IOException) {
            throw PairingRejected(PairingRejected.Reason.INCOMPLETE_RECEIPT)
        }
        // Only an exact, terminated DENIED after the signed reply is a peer refusal.
        val reply = line(67, receipt = true)
        if (reply == "OK $id") return
        throw PairingRejected(when {
            reply == "DENIED" && code.isEmpty() -> PairingRejected.Reason.DENIED
            reply == "DENIED" -> PairingRejected.Reason.INVITE_DENIED
            reply.isEmpty() || "OK $id".startsWith(reply) -> PairingRejected.Reason.INCOMPLETE_RECEIPT
            reply.matches(Regex("OK [0-9a-f]{64}")) -> PairingRejected.Reason.WRONG_PHONE
            else -> PairingRejected.Reason.INVALID_RECEIPT
        })
    }
}
