package cn.pocket.assistant.device

import org.junit.Assert.*
import org.junit.Test

class PhoneControlPolicyTest {
    private val full = AppControlPolicy(AppDecision.ALLOW, true, true, true)
    private val ask = full.copy(decision = AppDecision.ASK)

    @Test fun persistentAllowExecutesWithoutPerTaskGrantAndSurvivesNewTasks() {
        val gate = TaskApprovalRegistry()
        gate.begin("调节空调")
        assertTrue(gate.permits("example.remote", full, "click_node"))
        assertTrue(gate.permits("example.remote", full, "click_point"))
        gate.end()
        assertFalse(gate.permits("example.remote", full, "click_node"))
        gate.begin("另一个明确任务")
        assertTrue(gate.permits("example.remote", full, "open_app"))
    }
    @Test fun askNeedsOneGrantForExactAppAndScopes() {
        val gate = TaskApprovalRegistry()
        gate.begin("遥控")
        assertFalse(gate.permits("example.remote", ask, "click_node"))
        assertTrue(gate.grant("example.remote", ask, gate.revision()))
        assertTrue(gate.permits("example.remote", ask, "click_node"))
        assertTrue(gate.permits("example.remote", ask, "swipe_screen"))
        assertFalse(gate.permits("example.other", ask, "click_node"))
        assertFalse(gate.permits("example.remote", ask.copy(write = false), "read_screen"))
    }
    @Test fun askGrantEndsWithTaskAndCannotApproveAnotherTask() {
        val gate = TaskApprovalRegistry()
        gate.begin("第一任务")
        val revision = gate.revision()
        gate.grant("example.remote", ask, revision)
        gate.begin("第二任务")
        assertFalse(gate.permits("example.remote", ask, "click_node"))
        assertFalse(gate.grant("example.remote", ask, revision))
    }
    @Test fun stoppingOrRevokingBlocksEvenPersistedAllowInCurrentTask() {
        val gate = TaskApprovalRegistry()
        gate.begin("遥控")
        assertTrue(gate.permits("example.remote", full, "click_node"))
        gate.revoke("example.remote")
        assertFalse(gate.permits("example.remote", full, "click_node"))
        assertFalse(gate.grant("example.remote", full, gate.revision()))
        gate.end()
        assertFalse(gate.isActive())
    }
    @Test fun policyChangesWhilePromptIsOpenRejectPendingAnswer() {
        val gate = TaskApprovalRegistry()
        gate.begin("遥控")
        val revision = gate.revision()
        gate.revoke("example.remote")
        assertFalse(gate.grant("example.remote", ask, revision))
    }
    @Test fun denyAlwaysOverridesScopesAndSensitivePreference() {
        val gate = TaskApprovalRegistry()
        gate.begin("遥控")
        val denied = full.copy(decision = AppDecision.DENY, confirmSensitive = false)
        assertFalse(gate.permits("example.remote", denied, "capture_screen"))
        assertFalse(gate.grant("example.remote", denied, gate.revision()))
    }
    @Test fun readOnlyCannotMutateAndInputNeedsBothScopes() {
        assertTrue(full.copy(act = false).permits("read_screen"))
        assertTrue(full.copy(act = false).permits("capture_screen"))
        assertFalse(full.copy(act = false).permits("click_point"))
        assertFalse(full.copy(act = false).permits("input_text"))
        assertFalse(full.copy(write = false).permits("input_text"))
        assertFalse(full.copy(read = false).permits("click_node"))
    }
    @Test fun unknownToolsNeverBecomeAllowedFromGenericActScope() {
        assertFalse(full.permits("arbitrary_shell"))
        assertFalse(full.permits("unknown"))
    }
    @Test fun sensitivePreferenceDoesNotModifyGrantedScopes() {
        assertTrue(full.copy(confirmSensitive = false).permits("click_node"))
        assertFalse(full.copy(act = false, confirmSensitive = false).permits("click_node"))
    }
    @Test fun paymentDenyAndSensitiveActionsAreSeparateRules() {
        listOf("微信转账一百元", "确认付款", "立即充值", "立即购买", "提交订单", "Confirm purchase", "PAYMENT").forEach { assertTrue(it, DeviceSafety.isPaymentText(it)) }
        listOf("打开智能遥控", "把空调调到26度", "设置媒体音量", "打开手电筒").forEach { assertFalse(it, DeviceSafety.isPaymentText(it)) }
        assertTrue(DeviceSafety.isSensitiveMutation("发送消息"))
        assertTrue(DeviceSafety.isSensitiveMutation("清空所有记录"))
        assertTrue(DeviceSafety.isFinancialPackage("com.eg.android.AlipayGphone"))
        assertTrue(DeviceSafety.isFinancialPackage("example.wallet.android"))
        assertFalse(DeviceSafety.isFinancialPackage("example.remote"))
    }
    @Test fun normalizedCoordinatesRejectNonFiniteAndOutOfBounds() {
        listOf(Double.NaN, Double.POSITIVE_INFINITY, -0.001, 1000.001).forEach { assertFalse(DeviceSafety.validCoordinate(it)) }
        listOf(0.0, 1000.0, 500.5).forEach { assertTrue(DeviceSafety.validCoordinate(it)) }
    }
    @Test fun volumeMatchesActualHardwareRangeAndRoundsPredictably() {
        assertEquals(0, DeviceValueRules.volumeIndex(0, 0, 15))
        assertEquals(15, DeviceValueRules.volumeIndex(100, 0, 15))
        assertEquals(6, DeviceValueRules.volumeIndex(40, 0, 15))
        assertEquals(40, DeviceValueRules.volumePercent(6, 0, 15))
        assertEquals(3, DeviceValueRules.volumeIndex(0, 3, 10))
        assertEquals(0, DeviceValueRules.volumePercent(3, 3, 3))
    }
    @Test fun volumeRejectsInvalidUserLevels() {
        for (percent in listOf(-1, 101, Int.MAX_VALUE)) {
            try { DeviceValueRules.volumeIndex(percent, 0, 15); fail("Should reject $percent") }
            catch (_: IllegalArgumentException) { }
        }
    }
}