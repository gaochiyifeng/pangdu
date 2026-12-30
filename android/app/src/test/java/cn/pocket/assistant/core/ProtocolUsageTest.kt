package cn.pocket.assistant.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProtocolUsageTest {
    private val c=Connection("test","openai","relay","https://example.test","test-key",Protocol.CHAT_COMPLETIONS)
    @Test fun malformedUsageCannotDiscardSuccessfulChat() {
        val result=ProtocolCodec.reply(c,"test-model",JSONObject("""{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],"usage":{"prompt_tokens":-1,"completion_tokens":"invalid"}}"""))
        assertEquals("ok",result.text);assertFalse(result.usage.hasTokenUsage)
    }
    @Test fun truncatedResponseStillCarriesRealUsageForLedger() {
        try {
            ProtocolCodec.reply(c,"test-model",JSONObject("""{"choices":[{"message":{"role":"assistant","content":"unfinished"},"finish_reason":"length"}],"usage":{"prompt_tokens":10,"completion_tokens":20,"total_tokens":30}}"""))
            fail("must reject incomplete answer")
        }catch(e:RelayException){assertEquals(30L,e.usage!!.totalTokens)}
    }
    @Test fun toolCallResponseCarriesUsageWithoutChangingArguments() {
        val result=ProtocolCodec.reply(c,"test-model",JSONObject("""{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"tool-1","type":"function","function":{"name":"get_volume","arguments":"{}"}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":100,"completion_tokens":12,"total_tokens":112}}"""))
        assertEquals("{}",result.toolCalls.single().arguments);assertEquals(112L,result.usage.totalTokens)
    }
    @Test fun responsesNullErrorIsNormalAndKeepsUsage() {
        val result=ProtocolCodec.reply(c.copy(protocol=Protocol.RESPONSES),"test-model",JSONObject("""{"status":"completed","error":null,"output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}],"usage":{"input_tokens":10,"output_tokens":20,"total_tokens":30}}"""))
        assertEquals("ok",result.text);assertEquals(30L,result.usage.totalTokens)
    }
}
