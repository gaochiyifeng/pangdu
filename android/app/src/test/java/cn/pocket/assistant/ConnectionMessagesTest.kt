package cn.pocket.assistant

import cn.pocket.assistant.integrations.MessageTarget
import cn.pocket.assistant.integrations.feishu.FeishuGatewayPhase
import cn.pocket.assistant.integrations.feishu.FeishuGatewayState
import cn.pocket.assistant.integrations.weixin.WeixinGatewayState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic UI state only. No storage, platform clients, or send operations. */
class ConnectionMessagesTest {
    @Test
    fun connectionListNeverShowsPairingCodeOrPrivateSenderId() {
        val pairing = FeishuGatewayState(
            phase = FeishuGatewayPhase.ONLINE,
            status = "在飞书发送绑定 TEST1234",
            bindingCode = "TEST1234"
        )
        assertEquals("收信连接在线 · 等待绑定", feishuReception(pairing))
        val bound = pairing.copy(bindingCode = null, boundSenderOpenId = "ou_fixture")
        assertEquals("收信连接在线 · 已绑定一个账号", feishuReception(bound))
        assertEquals("收信未开启", feishuReception(bound.copy(phase = FeishuGatewayPhase.STOPPED)))
    }

    @Test
    fun receivingStatusUsesChannelStateIndependentlyOfLastActivity() {
        val current = FeishuGatewayState(phase = FeishuGatewayPhase.ONLINE, status = "远程任务已结束")
        assertEquals("收信连接在线 · 尚未绑定账号", feishuReception(current))
        assertEquals("收信中断，正在重连", feishuReception(current.copy(phase = FeishuGatewayPhase.RECONNECTING)))
        assertEquals("收信连接异常", feishuReception(current.copy(phase = FeishuGatewayPhase.ERROR)))
        assertEquals("收信连接中", feishuReception(current.copy(phase = FeishuGatewayPhase.CONNECTING)))
    }

    @Test
    fun weixinBindingListeningOnlineAndReceiptAreDistinct() {
        val unbound = WeixinGatewayState(lastDeliveryNotice = "平台返回接受回执")
        assertEquals("收信未开启", weixinReception(unbound))
        val bound = unbound.copy(bound = true)
        assertEquals("已绑定 · 收信未开启", weixinReception(bound))
        val listening = bound.copy(listening = true)
        assertEquals("已绑定 · 正在连接或重连", weixinReception(listening))
        assertEquals("已绑定 · 收信连接在线", weixinReception(listening.copy(online = true)))
        assertTrue(DELIVERY_LIMIT.contains("无法确认对方是否收到或已读"))
    }

    @Test
    fun sameLabelDifferentPeopleOrGroupsHaveDistinctMaskedSummaries() {
        val person = MessageTarget(connectionId = "mock", fingerprint = "mock", label = "小组",
            receiveIdType = "open_id", receiveId = "ou_example_0012")
        assertEquals("小组（用户 · ID 尾号 0012）", person.recipientSummary())
        val group = person.copy(receiveIdType = "chat_id", receiveId = "oc_example_0034")
        assertEquals("小组（群 · ID 尾号 0034）", group.recipientSummary())
    }

    @Test
    fun acceptedIsNotDisplayedAsDeliveredOrRead() {
        val response = JSONObject().put("state", "ACCEPTED_BY_PLATFORM").put("message", "已送达")
        val summary = feishuTestReceipt(response)
        assertTrue(summary.contains("飞书已接受机器人消息"))
        assertTrue(summary.contains("无法确认对方是否收到或已读"))
        assertFalse(summary.contains("已送达"))
        assertTrue(feishuTestReceipt(response.put("deduplicated", true)).contains("本次未重发"))
    }

    @Test
    fun ambiguousAndUnsavedReceiptsRecommendVerificationBeforeRetrying() {
        for (state in listOf("PENDING", "UNKNOWN", "unexpected")) {
            val text = feishuTestReceipt(JSONObject().put("state", state))
            assertTrue(text.contains("先到飞书"))
            assertFalse(text.contains("已接受"))
        }
        val unsaved = JSONObject().put("state", "UNKNOWN").put("receipt_saved", false)
        assertTrue(feishuTestReceipt(unsaved).contains("未能保存回执"))
    }

    @Test
    fun manualCheckAndRejectionCannotBeConfusedWithPlatformAcceptance() {
        val checked = feishuTestReceipt(JSONObject().put("state", "CHECKED").put("deduplicated", true))
        assertTrue(checked.contains("本次未重发"))
        assertTrue(checked.contains("未确认送达或已读"))
        val failed = JSONObject().put("state", "FAILED").put("message", "该群尚未添加机器人。")
        assertEquals("该群尚未添加机器人。", feishuTestReceipt(failed))
    }
}
