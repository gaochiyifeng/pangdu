package cn.pocket.assistant.pc

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64

class PhoneProofTest {
    private val pin=Computer.fingerprint(byteArrayOf(1,2,3))
    private val token="f".repeat(32)
    private fun invite() = JSONObject().put("type","pangdu-pc").put("v",2).put("host","192.0.2.1")
        .put("name","test").put("user","qa").put("fingerprint",pin).put("pair",token)
    companion object {
        private val pair by lazy { KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair() }
    }

    @Test fun oneTimeInfoNeverBecomesPartOfABookmark() {
        val parsed=PcInvite.parse(invite().toString())
        assertEquals(token,parsed.code)
        val pc=parsed.computer
        assertFalse(pc.bookmark().toString().contains(token))
        assertEquals(pc,Computer.restore(pc.bookmark()))
        assertTrue(PcInvite.parse(invite().apply{remove("pair");put("v",1)}.toString()).code.isEmpty())
    }

    @Test fun pairingRequiresHostAccountAndRestrictedPayload() {
        for ((field,value) in listOf("v" to 1, "v" to "2", "pair" to "", "pair" to "x".repeat(32),
                "user" to "", "fingerprint" to "", "pairedPhone" to "0".repeat(64),"cmd" to "no")) {
            assertThrows(Exception::class.java){ PcInvite.parse(invite().put(field,value).toString()) }
        }
    }

    @Test fun signatureBindsInviteAndChallengeAndOriginalFingerprint() {
        val proof=PhoneProof(pair.public as RSAPublicKey,pair.private)
        val challenge="0".repeat(32)
        val response=JSONObject(proof.answer(challenge,token,pin))
        val signed=Base64.getDecoder().decode(response.getString("signature"))
        fun matches(nonce:String=challenge,code:String=token,host:String=pin)=Signature.getInstance("SHA256withRSA").run {
            initVerify(pair.public); update("pangdu-phone-v1\n$nonce\n$code\n$host".toByteArray());verify(signed)
        }
        assertTrue(matches())
        assertFalse(matches("1".repeat(32)))
        assertFalse(matches(code=""))
        assertFalse(matches(host=Computer.fingerprint(byteArrayOf(0))))
        assertEquals(384,Base64.getDecoder().decode(response.getString("modulus")).size)
    }

    @Test fun signedLoginIsBoundToThisInvitationOnly() {
        val proof=PhoneProof(pair.public as RSAPublicKey,pair.private)
        val challenge="b".repeat(32)
        val header=byteArrayOf(0,0,0,7,115,115,104,45,114,115,97,0,0,0,3,1,0,1,0,0,1,-127,0)
        val encode=Base64.getEncoder()
        val appModulus=(pair.public as RSAPublicKey).modulus.toByteArray().copyOfRange(1,385)
        val appBlob=encode.encodeToString(header+appModulus)
        val different=appModulus.copyOf().also {it[32]=(it[32].toInt() xor 1).toByte()}
        val login=encode.encodeToString(header+different)
        val pinReply=JSONObject(proof.answer(challenge,token,pin,login))
        assertEquals(login,pinReply.getString("login"))
        assertFalse(JSONObject(proof.answer(challenge,token,pin)).has("login"))
        val signed=Base64.getDecoder().decode(pinReply.getString("signature"))
        assertTrue(Signature.getInstance("SHA256withRSA").run {
            initVerify(pair.public)
            update("pangdu-login-v1\n$challenge\n$token\n$pin\n$login".toByteArray())
            verify(signed)
        })
        assertThrows(IllegalArgumentException::class.java){proof.answer(challenge,"",pin,login)}
        for(bad in listOf("",appBlob,"A".repeat(544),login.dropLast(1)+"!",login+"\n")) {
            assertThrows(IllegalArgumentException::class.java){proof.answer(challenge,token,pin,bad)}
        }
    }

    @Test fun explicitDenialWrongIdentifierAndTruncatedReplyStopBeforeUse() {
        val proof=PhoneProof(pair.public as RSAPublicKey,pair.private)
        val pc=PcInvite.parse(invite().toString()).computer.copy(pairedPhone=proof.id)
        val challenge="b".repeat(32)
        for (reply in listOf("DENIED\n","OK "+"0".repeat(64)+"\n","","OK "+proof.id,"OK "+proof.id+"x\n")){
            assertThrows(PairingRejected::class.java){proof.exchange(("$challenge\n"+reply).byteInputStream(),{},pc,"")}
        }
        assertThrows(PairingRejected::class.java){proof.exchange("?\n".byteInputStream(),{fail()},pc,"")}
        assertThrows(PairingRejected::class.java){proof.exchange(("$challenge\n").byteInputStream(),{fail()},pc.copy(pairedPhone=""),"")}
        proof.exchange(("$challenge\nOK "+proof.id+"\n").byteInputStream(),{assertTrue(it.endsWith("\n"))},pc,"")
    }

    @Test fun unavailableAndIncompatibleHelpersDoNotRequestASignatureOrExposeRemoteOutput() {
        val proof = PhoneProof(pair.public as RSAPublicKey, pair.private)
        val pc = PcInvite.parse(invite().toString()).computer.copy(pairedPhone = proof.id)
        val privateText = "private-helper-output"
        for (hosted in listOf(false, true)) {
            for ((bytes, reason) in listOf(
                "" to PairingRejected.Reason.NO_RESPONSE,
                "\r\n" to PairingRejected.Reason.NO_RESPONSE,
                "abc" to PairingRejected.Reason.NO_RESPONSE,
                "DENIED\n" to PairingRejected.Reason.INCOMPATIBLE,
                "$privateText\n" to PairingRejected.Reason.INCOMPATIBLE,
                "$privateText\u0000\n" to PairingRejected.Reason.INCOMPATIBLE,
                "b".repeat(129) + "\n" to PairingRejected.Reason.INCOMPATIBLE,
                "a\r" + "b".repeat(31) + "\n" to PairingRejected.Reason.INCOMPATIBLE
            )) {
                val failure = assertThrows(PairingRejected::class.java) {
                    proof.exchange(bytes.byteInputStream(), { fail("unexpected write") }, pc, "", hosted)
                }
                assertEquals(reason, failure.reason)
                assertTrue(failure.hint.contains("连接检查"))
                assertFalse(failure.hint.contains(privateText) || failure.message.orEmpty().contains(privateText))
            }
        }
        val mismatch = assertThrows(PairingRejected::class.java) {
            proof.exchange("".byteInputStream(), { fail("unexpected write") }, pc.copy(pairedPhone = ""), "")
        }
        assertEquals(PairingRejected.Reason.LOCAL_MISMATCH, mismatch.reason)
        assertTrue(PairingRejected(PairingRejected.Reason.MISSING_KEY).hint.contains("原配对密钥"))
        assertTrue(PairingRejected(PairingRejected.Reason.KEY_UNAVAILABLE).hint.contains("解锁手机"))
    }

    @Test fun onlyACompleteDenialAfterProofIsAnExplicitRejection() {
        val proof = PhoneProof(pair.public as RSAPublicKey, pair.private)
        val pc = PcInvite.parse(invite().toString()).computer.copy(pairedPhone = proof.id)
        val challenge = "1".repeat(32) + "\r\n"
        val other = (if (proof.id.first() == '0') "1" else "0") + proof.id.drop(1)
        for ((reply, reason) in listOf(
            "DENIED\n" to PairingRejected.Reason.DENIED,
            "DENIED\r\n" to PairingRejected.Reason.DENIED,
            "DENIED" to PairingRejected.Reason.INCOMPLETE_RECEIPT,
            "DENIED\r" to PairingRejected.Reason.INCOMPLETE_RECEIPT,
            "DENIED \n" to PairingRejected.Reason.INVALID_RECEIPT,
            "DENIED\rX\n" to PairingRejected.Reason.INVALID_RECEIPT,
            "OK $other\n" to PairingRejected.Reason.WRONG_PHONE,
            "OK ${proof.id}" to PairingRejected.Reason.INCOMPLETE_RECEIPT,
            "OK ${proof.id}X\n" to PairingRejected.Reason.INVALID_RECEIPT,
            "private-pc-text\n" to PairingRejected.Reason.INVALID_RECEIPT
        )) {
            var writes = 0
            val failure = assertThrows(PairingRejected::class.java) {
                proof.exchange((challenge + reply).byteInputStream(), { writes++ }, pc, "")
            }
            assertEquals(1, writes)
            assertEquals(reason, failure.reason)
            assertFalse(failure.hint.contains("private-pc-text") || failure.hint.contains(other))
        }
        val invitation = assertThrows(PairingRejected::class.java) {
            proof.exchange((challenge + "DENIED\n").byteInputStream(), {}, pc, token)
        }
        assertEquals(PairingRejected.Reason.INVITE_DENIED, invitation.reason)
        assertFalse(invitation.hint.contains(token))
        proof.exchange((challenge + "OK ${proof.id}\r\n").byteInputStream(), {}, pc, "")
    }

    @Test fun interruptedReadsAndWritesKeepTheirPairingPhasePrivate() {
        val proof = PhoneProof(pair.public as RSAPublicKey, pair.private)
        val pc = PcInvite.parse(invite().toString()).computer.copy(pairedPhone = proof.id)
        val challenge = "0".repeat(32) + "\n"
        for (prefix in listOf("", challenge)) {
            val stream = object : InputStream() {
                var index = 0
                override fun read(): Int = if (index < prefix.length) prefix[index++].code
                    else throw IOException("private-read-error")
            }
            val failure = assertThrows(PairingRejected::class.java) { proof.exchange(stream, {}, pc, "") }
            assertEquals(if (prefix.isEmpty()) PairingRejected.Reason.NO_RESPONSE
                else PairingRejected.Reason.INCOMPLETE_RECEIPT, failure.reason)
            assertFalse(failure.hint.contains("private-read-error"))
        }
        val failedWrite = assertThrows(PairingRejected::class.java) {
            proof.exchange(challenge.byteInputStream(), { throw IOException("private-write-error") }, pc, "")
        }
        assertEquals(PairingRejected.Reason.INCOMPLETE_RECEIPT, failedWrite.reason)
        assertFalse(failedWrite.hint.contains("private-write-error"))
    }

    @Test fun hostedChallengeStopsBeforeAnyWriteIfNotReadyAndLeavesAgentFramesIntact() {
        val proof=PhoneProof(pair.public as RSAPublicKey,pair.private)
        val pc=PcInvite.parse(invite().toString()).computer.copy(pairedPhone=proof.id)
        val unavailable="""{"pangdu":"error","code":"NOT_READY"}"""+"\n"
        assertThrows(HostedAgentUnavailable::class.java) {
            proof.exchange(unavailable.byteInputStream(),{fail()},pc,"",hosted=true)
        }
        val challenge="b".repeat(32)
        val channel=(challenge+"\nOK "+proof.id+"\nNEXT\n").byteInputStream()
        var sent=0
        proof.exchange(channel,{sent++},pc,"",hosted=true)
        assertEquals(1,sent)
        assertEquals("NEXT",channel.bufferedReader().readLine())
        assertThrows(PairingRejected::class.java) {
            proof.exchange((challenge+"\nDENIED\n").byteInputStream(),{},pc,"",hosted=true)
        }
    }

    @Test fun newAddressRetainsHistoryOnlyForTheSameVerifiedIdentity() {
        val pc=PcInvite.parse(invite().toString()).computer.copy(pairedPhone="1".repeat(64))
        val restored=Computer.restore(pc.bookmark())
        assertEquals(pc,restored)
        assertTrue(pc.sameSessionOwner(restored.copy(host="2001:db8::2")))
        assertFalse(pc.sameSessionOwner(restored.copy(user="other")))
        assertFalse(pc.sameSessionOwner(restored.copy(pairedPhone="")))
        assertFalse(pc.sameSessionOwner(restored.copy(port=8888)))
        val unknown=pc.copy(fingerprint="",pairedPhone="")
        assertFalse(unknown.sameSessionOwner(unknown.copy(host="other.example")))
    }
}
