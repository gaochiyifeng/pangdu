package cn.pocket.assistant

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.pocket.assistant.cards.CardParser
import cn.pocket.assistant.parcels.Parcel
import cn.pocket.assistant.ui.CardContent
import cn.pocket.assistant.ui.PickupPanel
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class LifeResultCardInstrumentedTest {
    @get:Rule val ui = createComposeRule()

    @Test fun pickupCodesAreLocalHiddenAndRemovedOnlyByTap() {
        val reads = AtomicInteger()
        val marks = AtomicInteger()
        val item = Parcel("1-5-4321","菜鸟驿站","中通",1L)
        ui.setContent {
            PickupPanel({
                reads.incrementAndGet()
                if (marks.get() == 0) listOf(item) else emptyList()
            }, { check(it == item); marks.incrementAndGet() })
        }
        ui.onNodeWithText(item.code).assertDoesNotExist()
        check(reads.get()==0)
        ui.onNodeWithText("查看本机取件码").performClick()
        ui.waitUntil(6000) { ui.onAllNodesWithText(item.code).fetchSemanticsNodes().size==1 }
        ui.onNodeWithText("收起").performClick()
        ui.onNodeWithText(item.code).assertDoesNotExist()
        check(marks.get()==0)
        ui.onNodeWithText("查看本机取件码").performClick()
        ui.waitUntil(6000) { ui.onAllNodesWithText(item.code).fetchSemanticsNodes().size==1 }
        ui.onNodeWithText("已取").performClick()
        ui.waitUntil(6000) { ui.onAllNodesWithText("当前没有待取件").fetchSemanticsNodes().size==1 }
        ui.onNodeWithText(item.code).assertDoesNotExist()
        check(marks.get()==1)
    }

    @Test fun itemsOnlyComparisonIsVisible() {
        val card=CardParser.parse("""{"type":"compare","title":"报价","items":[{"title":"平台 A"}]}""")
        ui.setContent { CardContent(card) }
        ui.onNodeWithText("平台 A").assertIsDisplayed()
    }

    @Test fun unreadableStoreIsNotReportedEmpty() {
        ui.setContent { PickupPanel({ throw java.io.IOException("test") }, { error("unexpected action") }) }
        ui.onNodeWithText("查看本机取件码").performClick()
        ui.waitUntil(6000) { ui.onAllNodesWithText("未能更新，请收起后重试").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("当前没有待取件").assertDoesNotExist()
    }

    @Test fun priceSummaryExpandsWithoutExposingControlsToOrder() {
        val card=CardParser.parse("""{"type":"compare","title":"同规格报价","columns":["平台","应付(元)","核对结果和报价明细"],"rows":[{"cells":["京东","26.19","按明细估算
运费 1.00"],"highlight":true}]}""")
        ui.setContent { CardContent(card) }
        ui.onNodeWithText("¥26.19").assertIsDisplayed()
        ui.onNodeWithText("运费 1.00").assertDoesNotExist()
        ui.onNodeWithText("查看明细").performClick()
        ui.onNodeWithText("运费 1.00").assertIsDisplayed()
        ui.onNodeWithText("收起明细").performClick()
        ui.onNodeWithText("运费 1.00").assertDoesNotExist()
        ui.onNodeWithText("帮我加入购物车").assertDoesNotExist()
    }
}
