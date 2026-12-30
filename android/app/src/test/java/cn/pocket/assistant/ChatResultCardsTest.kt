package cn.pocket.assistant

import cn.pocket.assistant.cards.CardParseException
import cn.pocket.assistant.cards.CardTools
import cn.pocket.assistant.core.ToolCall
import cn.pocket.assistant.core.Turn
import cn.pocket.assistant.parcels.ParcelRepository
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ChatResultCardsTest {
    private val legacy = """{"type":"parcels","title":"取件码 32-1-5678"}"""
    private val comparison = """{"type":"compare","title":"同款实付"}"""
    private val request = ToolCall("a", "parcel_list", "{}")

    @Test fun multipleCardsSurviveWithoutProtocolMessagesOrBranchIndexChanges() {
        val turns = listOf(Turn("user","取件和比价"), Turn("assistant", "hidden", listOf(request)),
            Turn("tool","hidden reply",toolCallId = "a",card = LOCAL_PICKUPS_CARD),
            Turn("tool","unrelated",toolCallId = "b"),
            Turn("tool","raw JSON",toolCallId = "c",card = comparison),
            Turn("assistant","最后的总结"))
        val state = StoredState(sessions = mapOf("s" to turns))
        val visible = visibleChatTurns(StateJson.decode(StateJson.encode(state)).sessions.getValue("s"))
        assertEquals(listOf(0,2,4,5),visible.map { it.index })
        assertEquals(listOf(LOCAL_PICKUPS_CARD,comparison),visible.mapNotNull { it.value.card })
        assertEquals(listOf("取件和比价","","","最后的总结"),visible.map { it.value.text })
    }

    @Test fun archivedCardsDoNotStorePickupNumbersOrLoseOtherCards() {
        val state = StoredState(sessions = mapOf("s" to listOf(Turn("assistant","",listOf(request),card=legacy),
            Turn("assistant","internal",listOf(request),card=comparison))))
        val encoded = StateJson.encode(state)
        assertFalse(encoded.contains("32-1-5678"))
        val visible = visibleChatTurns(StateJson.decode(encoded).sessions.getValue("s"))
        assertEquals(listOf(LOCAL_PICKUPS_CARD,comparison),visible.map { it.value.card })
        assertTrue(visible.all { it.value.text.isEmpty() })
    }

    @Test(expected = CardParseException::class) fun genericCardCannotImpersonatePickupStore() {
        CardTools.execute(ToolCall("c","show_card", JSONObject().put("card",legacy).toString()))
    }

    @Test fun originalToolReplyIsNotCopiedToBranchesOtherProvidersOrStorage() {
        val tool = Turn("tool", """{"pc_request":true,"state":"completed","reply":"raw-pc-only"}""", toolCallId="p")
        val proposal = Turn("assistant","",listOf(ToolCall("p","pc_run_agent","sensitive-proposal")),native="raw-native")
        val turns = listOf(proposal,tool,Turn("assistant","visible summary"))
        val portable = ConversationReplay.forRequest(turns,turns.size)
        val local = ConversationReplay.forRequest(turns,0)
        assertTrue(local[1].text.contains("raw-pc-only"))
        val key="parent"
        val initial = StoredState(sessions=mapOf(key to turns), conversationRoutes=mapOf(key to ConversationRoute("a","b",false)))
        val child = ConversationState.branch(initial,key,2,123456L)
        val copied=child.sessions.getValue(requireNotNull(child.activeConversationKey))
        for (text in listOf(portable.toString(),copied.toString(),StateJson.encode(initial))) {
            assertFalse(text.contains("raw-pc-only") || text.contains("raw-native") || text.contains("sensitive-proposal"))
            assertTrue(text.contains("completed") && text.contains("visible summary"))
        }
    }

    @Test fun oldButtonCannotRemoveReusedCode() {
        var now=1_800_000_000_000L
        val file = File.createTempFile("parcel-check",".json")
        try {
            file.writeText("[]")
            val repo = ParcelRepository(file) { now }
            val first=repo.addFromTexts(listOf("菜鸟驿站取件码 32-1-5678")).single()
            now+=31L*86_400_000
            val next=repo.addFromTexts(listOf("菜鸟驿站取件码 32-1-5678")).single()
            repo.removeByCode(first.code,first.createdAt)
            assertEquals(next,repo.load().single())
            repo.removeByCode(next.code,next.createdAt)
            assertTrue(repo.load().isEmpty())
        } finally { file.delete() }
    }
}
