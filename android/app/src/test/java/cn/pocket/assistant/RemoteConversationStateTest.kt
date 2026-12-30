package cn.pocket.assistant

import cn.pocket.assistant.core.Turn
import org.junit.Assert.*
import org.junit.Test

class RemoteConversationStateTest {
    private val route = ConversationRoute("c", "m", false)
    @Test fun incomingMessageKeepsLocalChatSelectionAndHistoryAndUsesSeparateRemoteConversation() {
        val local = ConversationState.fresh(StoredState(), route, 1, "local")
        val localKey = local.activeConversationKey!!
        val state = local.copy(sessions = local.sessions + (localKey to listOf(Turn("user", "本机聊天"))))
        val first = RemoteConversationState.select(state, "feishu-a", "sender-a", route, 2)
        assertEquals(localKey, first.state.activeConversationKey)
        assertEquals(state.selectedConnection, first.state.selectedConnection)
        assertEquals(state.sessions[localKey], first.state.sessions[localKey])
        assertNotEquals(localKey, first.key)
        val second = RemoteConversationState.select(first.state, "feishu-a", "sender-a", route.copy(modelId = "next"), 3)
        assertEquals(first.key, second.key)
        assertEquals("next", ConversationState.route(second.state, second.key)!!.modelId)
        assertEquals("m", second.state.selectedModel)
    }
    @Test fun differentSendersAndConnectionsCannotShareTheSameHistory() {
        val a = RemoteConversationState.select(StoredState(), "feishu-a", "sender-a", route, 1)
        val b = RemoteConversationState.select(a.state, "feishu-a", "sender-b", route, 1)
        val c = RemoteConversationState.select(b.state, "feishu-b", "sender-a", route, 1)
        assertEquals(3, setOf(a.key, b.key, c.key).size)
    }
    @Test fun archivingRemoteChatAllowsANewChatWithoutOverwritingTheArchivedOne() {
        val first = RemoteConversationState.select(StoredState(), "feishu-a", "sender-a", route, 1)
        val archived = ConversationState.archive(first.state, first.key, 1)
        val second = RemoteConversationState.select(archived, "feishu-a", "sender-a", route, 1)
        assertNotEquals(first.key, second.key)
        assertTrue(first.key in second.state.archivedConversationKeys)
        assertTrue(first.key in second.state.sessions)
    }

    @Test fun switchingControlScopeCannotReplayDeviceResultsToChatAndModelSwitchStaysInScope() {
        val first = RemoteConversationState.select(StoredState(), "a", "b", route.copy(control = true), 10)
        val controlState = first.state.copy(sessions = mapOf(first.key to listOf(Turn("assistant", "private device data"))))
        val chat = RemoteConversationState.select(controlState, "a", "b", route, 11)
        assertNotEquals(first.key, chat.key)
        assertTrue(chat.state.sessions.getValue(chat.key).isEmpty())
        assertEquals("private device data", chat.state.sessions.getValue(first.key).single().text)
        val next = RemoteConversationState.select(chat.state, "a", "b", route.copy(modelId = "m2"), 12)
        assertEquals(chat.key, next.key)
        val weixin = RemoteConversationState.select(next.state, "a", "b", route, 13, "weixin")
        assertNotEquals(chat.key, weixin.key)
    }
    @Test fun neverReusesLegacyOrRevokedTranscriptsOrMissingSender() {
        val first = RemoteConversationState.select(StoredState(), "a", "b", route, 10)
        val old = first.key.replace("-v2-chat-", "-")
        val state = first.state.copy(sessions = mapOf(old to listOf(Turn("user", "old")), first.key to emptyList()),
            readOnlyConversationKeys = setOf(first.key))
        val next = RemoteConversationState.select(state, "a", "b", route, 11)
        assertTrue(next.key !in state.sessions)
        assertTrue(old in next.state.sessions)
        assertTrue(first.key in next.state.readOnlyConversationKeys)
        assertTrue(runCatching { RemoteConversationState.select(state, "a", "", route, 12) }.isFailure)
    }
    @Test fun usbSetupNeverOpensNetworkAdb() {
        val path = "/storage/emulated/0/Android/data/cn.pocket.assistant/files/usb-start.sh"
        assertEquals("adb shell sh /sdcard/Android/data/cn.pocket.assistant/files/usb-start.sh",
            com.wangzan101.mika.core.shell.HelperHandoff.usbCommand(path))
    }
}
