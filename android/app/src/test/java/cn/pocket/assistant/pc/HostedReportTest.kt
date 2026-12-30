package cn.pocket.assistant.pc

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64
import java.security.MessageDigest

class HostedReportTest {
    private val grant="e".repeat(32)
    private val body=("# 归档\n"+"测".repeat(8000)+"🌟").toByteArray()
    private val digest=MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
    private val report=HostedReport(grant,3,body.size,digest)
    private fun meta()=JSONObject().put("pangdu","result").put("instance",grant).put("promptId",3)
        .put("bytes",body.size).put("sha256",digest)
    private fun payload()=meta().put("pangdu","resultData").put("data",Base64.getEncoder().encodeToString(body))

    @Test fun exactPlainBytesMustMatchTheActiveGrantAndQuestion() {
        val req=JSONObject(report.request())
        assertEquals(4,req.length())
        assertEquals("fetchResult",req.getString("pangdu"))
        assertEquals(report,HostedReport.from(meta(),grant,3))
        assertArrayEquals(body,report.decode(payload()))
        for((field,value) in listOf("instance" to "a".repeat(32), "promptId" to 4, "promptId" to "3",
            "sha256" to "g".repeat(64), "pangdu" to "update")) {
            assertNull(report.decode(payload().put(field,value)))
            assertNull(HostedReport.from(meta().put(field,value),grant,3))
        }
        assertNull(HostedReport.from(meta(),grant,4))
        assertNull(HostedReport.from(meta(),null,3))
        for(size in listOf(-1,0,262145,Int.MAX_VALUE))assertNull(HostedReport.from(meta().put("bytes",size),grant,3))
        assertNotNull(HostedReport.from(meta().put("bytes",262144),grant,3))
        assertNull(report.decode(payload().put("data","*".repeat(4*((body.size+2)/3)))))
        assertNull(report.decode(payload().put("data",Base64.getEncoder().encodeToString(ByteArray(body.size)))))
    }

    private fun attached(resumed:Boolean, enabled:Boolean=true, busy:Boolean=false):AgentWire {
        val wire=AgentWire("C:\\Office",AgentSpec.CODEX_CLI)
        val attach=JSONObject(wire.init().lineSequence().first())
        assertTrue(attach.getBoolean("resultV1"))
        wire.receive("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}"""){}
        wire.receive("""{"jsonrpc":"2.0","id":2,"result":{"sessionId":"x"}}"""){}
        wire.receiveParsed(JSONObject().put("pangdu","attached").put("instance",grant).put("resultV1",enabled)
            .put("resumed",resumed).put("busy",busy).put("promptId",if(resumed)3 else 2)){}
        return wire
    }

    @Test fun cancelledFailedOrBusyCannotSupplyAnOlderAnswer() {
        for(end in listOf("cancelled","refusal","max_tokens","end_turn")){
            val wire=attached(false)
            wire.prompt("读测试文件")
            wire.receiveParsed(meta()){}
            assertNull(wire.report)
            if(end=="end_turn")wire.cancel()
            wire.receiveParsed(JSONObject().put("jsonrpc","2.0").put("id",3)
                .put("result",JSONObject().put("stopReason",end))){}
            wire.receiveParsed(meta()){}
            assertNull(wire.report)
        }
    }

    @Test fun negotiatedSuccessfulReportDoesNotAlterTheChatPreview() {
        val wire=attached(false)
        wire.prompt("提问")
        wire.receive("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"x","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"内容"}}}}"""){}
        wire.receive("""{"jsonrpc":"2.0","id":3,"result":{"stopReason":"end_turn"}}"""){}
        wire.receiveParsed(meta()){fail()}
        assertEquals(report,wire.report)
        assertEquals("内容",wire.reply)
        wire.prompt("下一条")
        assertNull(wire.report)
        wire.receiveParsed(meta()){fail()}
        assertNull(wire.report)
    }

    @Test fun completedWhileDisconnectedIsStillAvailableAfterNegotiatedResume() {
        val wire=attached(true)
        wire.receiveParsed(meta()){}
        assertEquals(report,wire.report)
        assertFalse(wire.completed)
        assertEquals("",wire.reply)
        wire.receive("""{"pangdu":"resultUnavailable"}"""){}
        assertNull(wire.report)
        for(other in listOf(attached(true,false),attached(true,busy=true))){
            other.receiveParsed(meta()){}
            assertNull(other.report)
        }
    }

    @Test fun onlyKnownWindowsProjectCanBeSelectedAndItDoesNotSubmitAnything() {
        fun parse(agent:String,path:String) = HostedWorkspace.parse(JSONObject(HostedWorkspace.REQUEST)
            .put("agent",agent).put("cwd",path).toString())
        val form=ComputerForm(null,null)
        form.useWorkspace(parse("ANTIGRAVITY","D:\\验证 报告"))
        form.suggest(mapOf(AgentSpec.CODEX_CLI to ""))
        assertEquals(AgentSpec.ANTIGRAVITY,form.agent)
        assertEquals("D:\\验证 报告",form.directory)
        assertTrue(form.hosted)
        assertFalse(form.resume)
        for(bad in listOf("relative","\\\\host\\share","C:\\demo\nnext","C:\\\u202efile","D:folder"))
            assertThrows(IllegalArgumentException::class.java){parse("CODEX",bad)}
        assertThrows(IllegalArgumentException::class.java){parse("CUSTOM","D:\\test")}
    }
}
