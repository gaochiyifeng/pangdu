package cn.pocket.assistant.usage

import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.Protocol
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.math.BigDecimal

class UsageLedgerTest {
    @get:Rule val temporary=TemporaryFolder()
    private fun connection()=Connection("relay","openai","My relay","https://merchant.example/private/prefix","secret-api-key",Protocol.RESPONSES)
    private fun price(input:String)=PriceRule("relay",currency="USD",inputPerMillion=BigDecimal(input),outputPerMillion=BigDecimal("2"))
    private val usage=ApiUsage(inputTokens=1000,outputTokens=100,totalTokens=1100)
    @Test fun requestStartCapturesPriceAndDuplicateRecordIsIgnored()=runBlocking {
        val file=File(temporary.root,"ledger.json");val ledger=UsageLedger(file)
        assertTrue(ledger.setPrice(price("1")))
        val before=ledger.begin(connection(),"model")
        assertTrue(ledger.setPrice(price("9")))
        assertTrue(ledger.record(before,usage))
        assertTrue(ledger.recordUnknown(before,"cancelled"))
        assertEquals(1,ledger.state.value.entries.size)
        assertEquals(0,BigDecimal("0.0012").compareTo(ledger.state.value.entries.single().cost.money!!.amount))
        assertFalse(file.readText().contains("secret-api-key"));assertFalse(file.readText().contains("private/prefix"))
        val restored=UsageLedger(file);restored.refresh()
        assertEquals(ledger.state.value.entries,restored.state.value.entries)
    }
    @Test fun modelPriceOverridesConnectionWithoutChangingOtherModels()=runBlocking {
        val ledger=UsageLedger(File(temporary.root,"rules.json"))
        ledger.setPrice(price("1"));ledger.setPrice(price("7").copy(modelId="special"))
        assertEquals(BigDecimal("7"),ledger.begin(connection(),"special").priceSnapshot!!.inputPerMillion)
        assertEquals(BigDecimal("1"),ledger.begin(connection(),"regular").priceSnapshot!!.inputPerMillion)
    }
    @Test fun historyAggregatesAcrossDetailLimitAndReloadWithoutLosingTotals()=runBlocking {
        val file=File(temporary.root,"bounded.json");val ledger=UsageLedger(file,limit=2)
        ledger.setPrice(price("1"))
        repeat(5) { assertTrue(ledger.record(ledger.begin(connection(),"model"),usage)) }
        assertEquals(2,ledger.state.value.entries.size);assertEquals(3L,ledger.state.value.prunedRequests)
        assertEquals(5,ledger.state.value.summary().requests);assertEquals(5500L,ledger.state.value.summary().total.known)
        assertEquals(0,BigDecimal("0.0060").compareTo(ledger.state.value.summary().costs.getValue("USD").estimated))
        val restored=UsageLedger(file,limit=2);restored.refresh()
        assertEquals(ledger.state.value.summary(),restored.state.value.summary())
        assertEquals(5,restored.state.value.groups().single().archive.summary.requests)
    }
    @Test fun archivedUnknownCountersAndCurrenciesArePreserved()=runBlocking {
        val ledger=UsageLedger(File(temporary.root,"unknown.json"),limit=1)
        ledger.recordUnknown(ledger.begin(connection(),"model"),"cancelled")
        ledger.record(ledger.begin(connection(),"model"),ApiUsage(reportedCost=Money(BigDecimal("0.123"),"CNY")))
        ledger.record(ledger.begin(connection(),"model"),ApiUsage(reportedCost=Money(BigDecimal("0.5"),"USD")))
        val s=ledger.state.value.summary()
        assertEquals(3,s.requests);assertEquals(3,s.total.unknownRequests);assertEquals(1,s.unknownCostRequests);assertEquals(setOf("USD","CNY"),s.costs.keys)
    }
    @Test fun corruptedFileRemainsUntouchedAndOnlyWarns()=runBlocking {
        val file=temporary.newFile("broken.json");file.writeText("broken-original")
        val ledger=UsageLedger(file);val t=ledger.begin(connection(),"model")
        assertFalse(ledger.record(t,usage));assertTrue(ledger.state.value.storageBlocked);assertNotNull(ledger.state.value.warning)
        assertEquals("broken-original",file.readText())
    }
    @Test fun failedWriteDoesNotThrowOrPretendRecordWasSaved()=runBlocking {
        val parent=temporary.newFile("not-a-directory");val ledger=UsageLedger(File(parent,"ledger.json"))
        val ticket=ledger.begin(connection(),"model")
        assertFalse(ledger.record(ticket,usage));assertTrue(ledger.state.value.entries.isEmpty());assertNotNull(ledger.state.value.warning)
    }
    @Test fun lostRecordCountSurvivesLaterPriceWritesAndRestart()=runBlocking {
        val parent=temporary.newFile("temporarily-blocked")
        val file=File(parent,"ledger.json");val ledger=UsageLedger(file)
        val lost=ledger.begin(connection(),"model")
        assertFalse(ledger.record(lost,usage));assertFalse(ledger.record(lost,usage))
        assertEquals(1L,ledger.state.value.lostRecords)
        assertTrue(ledger.state.value.warning!!.contains("当前进程"))
        assertTrue(parent.delete());assertTrue(parent.mkdir())
        assertTrue(ledger.setPrice(price("1")))
        assertTrue(ledger.state.value.warning!!.contains("1 次请求"))
        assertTrue(ledger.record(ledger.begin(connection(),"model"),usage))
        assertTrue(ledger.removePrice("relay",null))
        val restored=UsageLedger(file);restored.refresh()
        assertEquals(1L,restored.state.value.lostRecords);assertTrue(restored.state.value.warning!!.contains("累计统计不完整"))
        assertEquals(1,restored.state.value.summary().requests)
    }
    @Test fun successfulRetryOfSameTicketRecoversInMemoryLossWithoutDoubleCounting()=runBlocking {
        val parent=temporary.newFile("recoverable-block")
        val ledger=UsageLedger(File(parent,"ledger.json"));val ticket=ledger.begin(connection(),"model")
        assertFalse(ledger.record(ticket,usage));assertEquals(1L,ledger.state.value.lostRecords)
        assertTrue(parent.delete());assertTrue(parent.mkdir())
        assertTrue(ledger.record(ticket,usage));assertEquals(0L,ledger.state.value.lostRecords)
        assertNull(ledger.state.value.warning);assertEquals(1,ledger.state.value.entries.size)
    }
}
