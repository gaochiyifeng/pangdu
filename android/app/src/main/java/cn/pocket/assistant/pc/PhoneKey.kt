package cn.pocket.assistant.pc

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.jcraft.jsch.Identity
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64

/** Per-computer SSH key. Only the OpenSSH public line is exportable. */
internal class PhoneKey private constructor(private val label:String,private val signing:PrivateKey,private val pub:RSAPublicKey):Identity {
    private fun strings(vararg fields:ByteArray):ByteArray {
        val buf=ByteArrayOutputStream()
        DataOutputStream(buf).use {out->fields.forEach {out.writeInt(it.size);out.write(it)}}
        return buf.toByteArray()
    }
    override fun getPublicKeyBlob()=strings("ssh-rsa".toByteArray(),pub.publicExponent.toByteArray(),pub.modulus.toByteArray())
    fun publicLine()="ssh-rsa "+Base64.getEncoder().encodeToString(publicKeyBlob)+" pangdu-phone"
    override fun getSignature(data:ByteArray):ByteArray?=getSignature(data,"rsa-sha2-256")
    override fun getSignature(data:ByteArray,alg:String):ByteArray? {
        val jca=when(alg){
            "rsa-sha2-256"->"SHA256withRSA"
            "rsa-sha2-512"->"SHA512withRSA"
            else->return null
        }
        val sig=Signature.getInstance(jca).apply{initSign(signing);update(data)}.sign()
        return strings(alg.toByteArray(),sig)
    }
    override fun getAlgName()="ssh-rsa"
    override fun getName()=label
    override fun isEncrypted()=false
    override fun clear()=Unit
    override fun setPassphrase(passphrase:ByteArray?)=true
    companion object{
        private fun alias(id:String)="pangdu-ssh-"+java.util.UUID.fromString(id)
        private fun store()=KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
        fun remove(id:String){store().deleteEntry(alias(id))}
        fun exists(id:String)=store().containsAlias(alias(id))
        @Synchronized fun get(id:String,create:Boolean=false):PhoneKey{
            val name=alias(id)
            val keys=store()
            if(!keys.containsAlias(name) && create){
                val spec=KeyGenParameterSpec.Builder(name,KeyProperties.PURPOSE_SIGN)
                    .setKeySize(3072).setDigests(KeyProperties.DIGEST_SHA256,KeyProperties.DIGEST_SHA512)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1).build()
                KeyPairGenerator.getInstance("RSA","AndroidKeyStore").apply{initialize(spec)}.generateKeyPair()
            }
            return PhoneKey(name,keys.getKey(name,null) as PrivateKey,keys.getCertificate(name).publicKey as RSAPublicKey)
        }
    }
}

/** Only a previously successful SSH authentication may preselect a key.
 * No secret or public line is stored here. An address change on a pinned host is harmless. */
internal object PhoneLoginChoice {
    private fun preferences(context:Context) =
        context.getSharedPreferences("pc_login_choices",Context.MODE_PRIVATE)
    private fun marker(pc:Computer, key:PhoneKey):String {
        require(pc.fingerprint.isNotEmpty() && pc.user.isNotBlank())
        return Computer.fingerprint(listOf(pc.user, pc.fingerprint, pc.port.toString(),
            Computer.fingerprint(key.publicKeyBlob)).joinToString("\n").toByteArray(Charsets.UTF_8))
    }
    fun inspect(context:Context, pc:Computer):Pair<Boolean,Boolean> {
        val key=runCatching { PhoneKey.get(pc.id) }.getOrNull() ?: return false to false
        val selected=runCatching { preferences(context).getString(pc.id,null)==marker(pc,key) }.getOrDefault(false)
        return true to selected
    }
    fun clear(context:Context, id:String) {
        preferences(context).edit().remove(id).apply()
    }
    fun connect(client:PcTerminal, context:Context, pc:Computer, pass:ByteArray?, key:PhoneKey?,
                proof:PhoneProof?=null, inviteCode:String=""):String {
        if (pc.isTunnel) {
            return client.connect(pc, null, null, proof = proof, inviteCode = inviteCode)
        }
        val address=try {
            client.connect(pc,pass,key)
        } catch(e:Exception) {
            if(key!=null && e.message.orEmpty().contains("Auth fail",true)) runCatching { clear(context,pc.id) }
            throw e
        }
        runCatching {
            if(key==null) clear(context,pc.id)
            else preferences(context).edit().putString(pc.id,marker(pc,key)).apply()
        }
        return address
    }
}
