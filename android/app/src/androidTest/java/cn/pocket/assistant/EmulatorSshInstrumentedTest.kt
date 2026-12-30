package cn.pocket.assistant

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.pc.*
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Only the emulator's fixed alias for the local test host. The peer has no command interpreter. */
class EmulatorSshInstrumentedTest {
    @Test(timeout=60000) fun firstUseMismatchAndKeystoreEcho(){
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk") && args.containsKey("echo_port"))
        val expected=requireNotNull(args.getString("echo_pin"))
        val pc=Computer(name="QA",host="10.0.2.2",user="qa",port=args.getString("echo_port")!!.toInt()).checked()
        val id=UUID.randomUUID().toString()
        try{
            val identity=PhoneKey.get(id,true)
            for (pin in listOf("",Computer.fingerprint(byteArrayOf(9)))) {
                PcTerminal().use{terminal->
                    try {
                        terminal.connect(pc.copy(fingerprint=pin),null,identity)
                        fail("Unexpected authentication")
                    } catch(review:IdentityReview){
                        assertEquals(expected,review.actual)
                        assertEquals(pin.isNotBlank(),review.changed)
                    }
                }
            }
            PcTerminal().use { terminal ->
                assertEquals(pc.host,terminal.connect(pc.copy(fingerprint=expected),null,identity))
                val reader=terminal.shell(96,32).bufferedReader()
                terminal.resize(112,38)
                terminal.write("手机专用密钥 🙂\n")
                assertEquals("手机专用密钥 🙂",reader.readLine())
                // A numbered response from the peer is required for every timed request.
                if(args.getString("echo_samples") == "100"){
                    val micros = LongArray(100)
                    for(i in micros.indices){
                        val stamp = android.os.SystemClock.elapsedRealtimeNanos()
                        terminal.write("ping-$i\n")
                        assertEquals("pong-$i",reader.readLine())
                        micros[i] = (android.os.SystemClock.elapsedRealtimeNanos() - stamp) / 1000L
                    }
                    InstrumentationRegistry.getInstrumentation().sendStatus(2,android.os.Bundle().apply {
                        putString("stream","\nroundtrip_us=" + micros.joinToString(",") + "\n")
                    })
                }
            }
        }finally{PhoneKey.remove(id)}
    }
}
