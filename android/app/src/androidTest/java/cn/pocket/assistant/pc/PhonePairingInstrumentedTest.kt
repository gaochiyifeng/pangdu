package cn.pocket.assistant.pc

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.BuildConfig
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID

/** Test-only. The host fixture handles enrollment, verification and a revoked device. */
class PhonePairingInstrumentedTest {
    @Test(timeout=100000) fun windowsApprovalNewChallengeAndRevocation() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk") && args.containsKey("proof_fixture"))
        val invite=PcInvite.parse(String(java.util.Base64.getDecoder().decode(args.getString("proof_qr")!!),Charsets.UTF_8))
        val pc=invite.computer
        check(pc.host=="10.0.2.2" && pc.user=="qa" && pc.port==args.getString("proof_fixture")!!.toInt())
        val loginOffer=args.getString("login_fixture")=="yes"
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val sshId=if(loginOffer) pc.id else UUID.randomUUID().toString()
        try {
            val orphan=pc.copy(pairedPhone="a".repeat(64))
            assertThrows(PairingKey.PhoneIdentityMissing::class.java){PairingKey.forEnrollment(orphan)}
            assertThrows(PairingRejected::class.java){PairingKey.get(pc.id,false)}
            val enroll=PairingKey.forEnrollment(pc)
            assertThrows(PairingKey.PhoneIdentityMissing::class.java){PairingKey.forEnrollment(orphan)}
            fun verify(target:Computer,code:String) {
                PcTerminal().use { client ->
                    if(loginOffer && code.isNotEmpty()) {
                        val oneTime=code.toByteArray()
                        try { PhoneLoginChoice.connect(client,context,target,oneTime,null) } finally { oneTime.fill(0) }
                    } else if(loginOffer) PhoneLoginChoice.connect(client,context,target,null,PhoneKey.get(sshId))
                    else client.connect(target,null,PhoneKey.get(sshId,true))
                    val proof=PairingKey.get(pc.id,false)
                    assertEquals(enroll.id,proof.id)
                    if(loginOffer && code.isNotEmpty()) {
                        PairingKey.requestLogin(client,target,proof,code,PhoneKey.get(sshId,true).publicKeyBlob)
                    } else PairingKey.exchange(client,target,proof,code)
                }
            }
            verify(pc,invite.code)
            val saved=Computer.restore(pc.copy(pairedPhone=enroll.id).bookmark())
            assertFalse(saved.bookmark().toString().contains(invite.code))
            if(loginOffer) assertEquals(true to false,PhoneLoginChoice.inspect(context,saved))
            verify(saved,"")
            if(loginOffer) {
                assertEquals(true to true,PhoneLoginChoice.inspect(context,saved))
                assertEquals(true to false,PhoneLoginChoice.inspect(context,saved.copy(user="other")))
                assertEquals(true to false,PhoneLoginChoice.inspect(context,saved.copy(port=22)))
            }
            assertThrows(PairingRejected::class.java) { verify(saved,"") }
        } finally { PhoneLoginChoice.clear(context,pc.id); PairingKey.remove(pc.id); PhoneKey.remove(sshId) }
    }
}
