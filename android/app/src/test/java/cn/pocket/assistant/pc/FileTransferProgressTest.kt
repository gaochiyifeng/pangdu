package cn.pocket.assistant.pc

import org.junit.Assert.*
import org.junit.Test

class FileTransferProgressTest {
    @Test fun onlyCountsNewBytesAndDropsSpeedToZeroOnStall() {
        var now = 0L
        val meter = FileTransferMeter { now }
        assertNull(meter.sample())
        val prefix = 7L shl 30
        meter.record(prefix)
        meter.record(prefix + 20L)
        now = 500
        assertNull(meter.sample()!!.bytesPerSecond)
        meter.record(prefix + 3_000L)
        now = 1_500
        val resumed = meter.sample()!!
        assertEquals(prefix, resumed.offset)
        assertEquals(prefix + 3_000L, resumed.position)
        assertEquals(2_000L, resumed.bytesPerSecond)
        now = 2_500
        assertEquals(0L, meter.sample()!!.bytesPerSecond)
    }

    @Test fun largeFilesAndEmptyFilesDoNotReportSuccessWhileWaitingForReceipt() {
        val max = 8L shl 30
        assertEquals(0, FileTransferProgress(0, 0, null).percent(0))
        assertEquals(50, FileTransferProgress(max / 2, 0, null).percent(max))
        assertEquals(99, FileTransferProgress(max, max, null).percent(max))
        assertEquals("0 B", transferSize(0))
        assertEquals("1.5 KiB", transferSize(1536))
        assertEquals("24 MiB", transferSize(24L shl 20))
        assertEquals("8 GiB", transferSize(max))
    }
}
