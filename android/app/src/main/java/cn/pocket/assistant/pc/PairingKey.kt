package cn.pocket.assistant.pc

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.interfaces.RSAPublicKey
import java.util.UUID
import java.util.Timer
import java.util.TimerTask

/** Dedicated per-bookmark Android Keystore alias. Never used for SSH login. */
internal object PairingKey {
    private fun alias(id:String) = "pangdu-pair-v1-" + UUID.fromString(id)
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    @Synchronized fun remove(id:String) = store().deleteEntry(alias(id))
    @Synchronized fun get(id:String, enroll:Boolean): PhoneProof = try {
        val name = alias(id)
        val store = store()
        if (!store.containsAlias(name)) {
            if (!enroll) throw PhoneIdentityMissing()
            val spec = KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_SIGN)
                .setKeySize(3072).setDigests(KeyProperties.DIGEST_SHA256)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1).build()
            KeyPairGenerator.getInstance("RSA","AndroidKeyStore").apply { initialize(spec) }.generateKeyPair()
        }
        PhoneProof(store.getCertificate(name).publicKey as RSAPublicKey,store.getKey(name,null) as PrivateKey)
    } catch (e: PairingRejected) {
        throw e
    } catch (_: Exception) {
        // A locked or unavailable keystore is not evidence that the phone was revoked.
        throw PairingRejected(PairingRejected.Reason.KEY_UNAVAILABLE)
    }

    // An existing bookmark must never silently enroll a new phone identity on the PC.
    fun forEnrollment(pc:Computer):PhoneProof {
        if (pc.pairedPhone.isEmpty()) return get(pc.id,true)
        val proof=get(pc.id,false)
        if (proof.id!=pc.pairedPhone) throw PhoneIdentityMissing(PairingRejected.Reason.LOCAL_MISMATCH)
        return proof
    }
    class PhoneIdentityMissing(reason: PairingRejected.Reason = PairingRejected.Reason.MISSING_KEY) :
        PairingRejected(reason)

    // Preserve the original JVM entry point used by the independent pairing and SSH clients.
    fun exchange(client:PcTerminal, pc:Computer, proof:PhoneProof, code:String = "") =
        exchangeChannel(client,pc,proof,code,null)

    fun requestLogin(client:PcTerminal, pc:Computer, proof:PhoneProof, code:String, publicBlob:ByteArray) {
        require(code.isNotEmpty())
        exchangeChannel(client,pc,proof,code,null,java.util.Base64.getEncoder().encodeToString(publicBlob))
    }

    fun exchangeHosted(client:PcTerminal, pc:Computer, proof:PhoneProof, stream:java.io.InputStream) =
        exchangeChannel(client,pc,proof,"",stream,hosted = true)

    // Bound the initial proof separately from the long transfer and PC approval window.
    fun exchangeFile(client:PcTerminal, pc:Computer, proof:PhoneProof, stream:java.io.InputStream) =
        exchangeChannel(client,pc,proof,"",stream)

    private fun exchangeChannel(client:PcTerminal, pc:Computer, proof:PhoneProof, code:String,
                                stream:java.io.InputStream?, login:String? = null, hosted:Boolean = false) {
        val timer = Timer("PangduPairDeadline",true)
        try {
            timer.schedule(object : TimerTask() {
                override fun run() { client.close() }
            }, if(code.isEmpty()) 32_000L else 95_000L)
            // Authenticate on the exact pipe that will carry the attach and all future prompts.
            val channel = stream ?: client.phoneChallenge(code.isNotEmpty())
            proof.exchange(channel, client::write, pc, code, hosted = hosted, login = login)
        } finally { timer.cancel() }
    }
}
