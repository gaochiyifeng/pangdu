package cn.pocket.assistant

import android.graphics.BitmapFactory
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.pc.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID

/** Fixed emulator-local synthetic peer. It has no real display or input. */
class DesktopLinkInstrumentedTest {
    @Test(timeout=60000) fun syntheticWindowsScreenRoundTrip(){
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(BuildConfig.DEBUG&&Build.MODEL.contains("sdk")&&args.containsKey("screen_fixture"))
        val identity=UUID.randomUUID().toString()
        val pc=Computer(name="Synthetic",host="10.0.2.2",user="qa",port=args.getString("screen_fixture")!!.toInt(),
            fingerprint=args.getString("screen_pin")!!).checked()
        try {
            PcTerminal().use { ssh ->
                ssh.connect(pc,null,PhoneKey.get(identity,true))
                val reader=ssh.desktop().bufferedReader()
                val peer=DesktopWire()
                fun next():DesktopFrame? {
                    val row=checkNotNull(reader.readLine())
                    require(row.length<=1_400_000)
                    return peer.receive(row)
                }
                fun checkFrame(id:Int){
                    val frame=checkNotNull(next())
                    assertEquals(id,frame.id)
                    val bitmap=BitmapFactory.decodeByteArray(frame.jpeg,0,frame.jpeg.size)
                    assertNotNull(bitmap)
                    assertEquals(frame.width,bitmap.width)
                    assertEquals(frame.height,bitmap.height)
                    bitmap.recycle()
                    ssh.write(peer.ack(id))
                }
                next()
                assertTrue(Regex("[0-9]{6}").containsMatchIn(peer.notice))
                next()
                checkFrame(1)
                assertNull(peer.gesture(1,"tap",5000,5000))
                next()
                assertTrue(peer.control)
                checkFrame(2)
                ssh.write(checkNotNull(peer.gesture(2,"tap",5000,5000)))
                ssh.write(checkNotNull(peer.gesture(2,"text",text="胖嘟")))
                ssh.write(checkNotNull(peer.gesture(2,"ENTER")))
                next()
                val offer=checkNotNull(peer.currentOffer())
                assertEquals("胖嘟互传",peer.resolveOffer(offer,true))
                assertNull(peer.resolveOffer(offer,true))
                next()
                assertFalse(peer.control)
                assertNull(peer.gesture(2,"ENTER"))
                next()
                assertTrue(peer.ended)
            }
        }finally{PhoneKey.remove(identity)}
    }
}
