package cn.pocket.assistant.pc

import android.app.Application
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.BuildConfig
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID

/** The local peer only advances after validating every byte from the preceding batch. */
class TerminalCursorSshInstrumentedTest {
    @Test(timeout = 95_000)
    fun cursorModeTracksSshOutputAndResetsOnReconnect() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk", ignoreCase = true) &&
            args.containsKey("cursor_port"))
        val pc = Computer(
            name = "QA", host = "10.0.2.2", user = "qa",
            port = requireNotNull(args.getString("cursor_port")).toInt(),
            fingerprint = requireNotNull(args.getString("cursor_pin")).also { require(it.isNotBlank()) }
        ).checked()
        val token = requireNotNull(args.getString("cursor_token"))
        require(Regex("[0-9a-f]{32}").matches(token))
        val inst = InstrumentationRegistry.getInstrumentation()
        val source = inst.targetContext
        val prefix = "cursor-${UUID.randomUUID()}"
        val app = object : Application() {
            init { attachBaseContext(source) }
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                source.getSharedPreferences(prefix, mode)
        }
        val store = ViewModelStore()
        lateinit var vm: ComputerSession
        fun <T> main(block: () -> T): T {
            var result: Result<T>? = null
            inst.runOnMainSync { result = runCatching(block) }
            return checkNotNull(result).getOrThrow()
        }
        fun awaitMarker(marker: String) {
            val deadline = SystemClock.elapsedRealtime() + 15_000
            while (SystemClock.elapsedRealtime() < deadline) {
                if (main { vm.connected && vm.ready && vm.terminal.contains(marker) }) return
                SystemClock.sleep(25)
            }
            error("Timed out waiting for $marker")
        }
        val keys = listOf(
            TerminalKey.UP, TerminalKey.DOWN, TerminalKey.LEFT, TerminalKey.RIGHT,
            TerminalKey.HOME, TerminalKey.END, TerminalKey.ESC, TerminalKey.TAB,
            TerminalKey.BACKSPACE, TerminalKey.ENTER, TerminalKey.INTERRUPT
        )
        fun session(done: String, vararg markers: String) {
            main { vm.connect(token, false, null, "") }
            for (marker in markers) {
                awaitMarker(marker)
                main { keys.forEach(vm::terminalKey) }
            }
            awaitMarker(done)
            main { vm.disconnect() }
        }

        try {
            main {
                vm = ComputerSession(app)
                store.put("cursor", vm)
                vm.remember(pc)
            }
            session("DONE-ONE", "NORMAL-1", "APP-2", "NORMAL-3", "APP-4")
            session("DONE-TWO", "FRESH-5")
        } finally {
            main { store.clear() }
            source.deleteSharedPreferences(prefix)
        }
    }
}
