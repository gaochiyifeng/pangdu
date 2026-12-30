package cn.pocket.assistant.device

import org.junit.Assert.assertEquals
import org.junit.Test

class BackgroundPolicyTest {
    @Test fun identifiesVendorFamiliesCaseInsensitivelyAndFallsBackSafely() {
        assertEquals(BackgroundGuide.VIVO, BackgroundGuide.identify("vivo", "iQOO", "Neo 10 Pro"))
        assertEquals(BackgroundGuide.VIVO, BackgroundGuide.identify("", "", "iQOO Neo10"))
        assertEquals(BackgroundGuide.OPPO, BackgroundGuide.identify("OPPO", "OnePlus", ""))
        assertEquals(BackgroundGuide.OPPO, BackgroundGuide.identify("", "oppo", ""))
        assertEquals(BackgroundGuide.XIAOMI, BackgroundGuide.identify("", " redmi ", ""))
        assertEquals(BackgroundGuide.XIAOMI, BackgroundGuide.identify("Xiaomi", "POCO", ""))
        assertEquals(BackgroundGuide.HONOR, BackgroundGuide.identify("HUAWEI", "HONOR", ""))
        assertEquals(BackgroundGuide.HUAWEI, BackgroundGuide.identify("Huawei", "", ""))
        assertEquals(BackgroundGuide.SAMSUNG, BackgroundGuide.identify("samsung", "", ""))
        assertEquals(BackgroundGuide.ANDROID, BackgroundGuide.identify("Android", "generic", ""))
    }

    @Test fun batteryExemptionDoesNotOverrideOtherRestrictions() {
        assertEquals("系统限制了后台活动", BackgroundStatus(true, false, true).status)
        assertEquals("省电模式开启中", BackgroundStatus(false, true, true).status)
        assertEquals("部分状态需手动检查", BackgroundStatus(null, false, true).status)
        assertEquals("正在使用系统电池优化", BackgroundStatus(false, false, false).status)
        assertEquals("系统未报告后台限制", BackgroundStatus(false, false, true).status)
    }

    @Test fun neverOffersRecoveryForDisabledOrAlreadyConnectedService() {
        assertEquals(AccessPrompt.OFF, accessPrompt(false, true, false))
        assertEquals(AccessPrompt.OFF, accessPrompt(false, false, false))
        assertEquals(AccessPrompt.CONNECTED, accessPrompt(true, true, false))
        assertEquals(AccessPrompt.DISMISSED, accessPrompt(true, false, true))
        assertEquals(AccessPrompt.OFFER, accessPrompt(true, false, false))
    }
}
