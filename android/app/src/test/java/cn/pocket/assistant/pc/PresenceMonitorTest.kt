package cn.pocket.assistant.pc

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PresenceMonitorTest {
    private val pc=Computer(name="测试",user="tester",host="pc.test",pairedPhone="a".repeat(64),
        fingerprint=Computer.fingerprint("local".toByteArray()))
    private val ts=1800000000000L
    private fun pulse(seen:Long=ts) = Presence.Record(seen,listOf("2606:4700:4700::1111"),pc)

    @Test fun listAllowsTwoLookupsAndRechecksConsentAfterWaiting()=runTest {
        val slots=ListPresenceSlots()
        var active=0
        var peak=0
        var allowed=true
        val calls=mutableListOf<Int>()
        val jobs=(0..4).map { id ->
            async {
                slots.lookup({id!=2 || allowed}) {
                    calls+=id
                    active++
                    peak=maxOf(peak,active)
                    delay(500)
                    active--
                    pulse()
                }
            }
        }
        runCurrent()
        assertEquals(listOf(0,1),calls)
        allowed=false
        jobs[3].cancel()
        advanceUntilIdle()
        assertEquals(listOf(0,1,4),calls)
        assertEquals(2,peak)
        assertNull(jobs[2].await())
        assertNotNull(jobs[4].await())
    }

    @Test fun leavingPageCancelsQueuedAndInflightCallsAndReleasesSlots()=runTest {
        val slots=ListPresenceSlots()
        var calls=0
        val group=launch {
            repeat(8) {
                launch { slots.lookup({true}) { calls++; awaitCancellation() } }
            }
        }
        runCurrent()
        group.cancelAndJoin()
        assertEquals(2,calls)
        assertNotNull(slots.lookup({true}){ pulse() })
    }

    @Test fun inactiveOrRevokedCannotPublishLateResults()=runTest {
        var active=false
        var calls=0
        val seen=mutableListOf<String>()
        val task:suspend ()->Unit = {
            monitorPresence({active},{calls++;delay(200);pulse()},{_,msg->seen.add(msg)},{ts+currentTime})
        }
        task()
        assertEquals(0,calls)
        active=true
        val job=launch { task() }
        runCurrent()
        active=false
        advanceUntilIdle()
        assertTrue(job.isCompleted)
        assertEquals(1,calls)
        assertTrue(seen.isEmpty())
    }

    @Test fun expiresBeforeRefreshAndDropsOldRoutesOnFailure()=runTest {
        var calls=0
        val seen=mutableListOf<Presence.Record?>()
        val job=launch {
            monitorPresence({true},{
                when(++calls){
                    1->pulse(ts-80_000)
                    2->throw java.io.IOException()
                    3->null
                    else->throw PairingRejected()
                }
            },{record,_->seen.add(record)},{ts+currentTime})
        }
        runCurrent()
        assertEquals(1,calls)
        assertNotNull(seen.single())
        advanceTimeBy(10_001L)
        assertNull(seen.last())
        assertEquals(1,calls)
        advanceUntilIdle()
        assertTrue(job.isCompleted)
        assertEquals(4,calls)
        assertEquals(90_000L,currentTime)
        assertTrue(seen.drop(1).all{it==null})
    }

    @Test fun cancelStopsInflightLookupAndPreventsFurtherCalls()=runTest{
        var calls=0
        var published=false
        val job=launch {
            monitorPresence({true},{calls++;awaitCancellation()},{_,_->published=true})
        }
        runCurrent()
        job.cancelAndJoin()
        advanceUntilIdle()
        assertEquals(1,calls)
        assertFalse(published)
    }

    @Test fun responseCannotMoveBetweenAccountsOrPairings(){
        val pulse=pulse()
        assertNotNull(pulse.propose(pc,ts))
        for(other in listOf(pc.copy(user="x"),pc.copy(id="other"),pc.copy(pairedPhone="b".repeat(64)),
            pc.copy(port=2211),pc.copy(fingerprint=Computer.fingerprint("another".toByteArray())))){
            assertNull(pulse.propose(other,ts))
        }
    }
}
