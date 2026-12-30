@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package cn.pocket.assistant

import android.app.UiAutomation
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.execution.WirelessAdbCredentials
import cn.pocket.assistant.updates.UpdateClient
import cn.pocket.assistant.updates.UpdateStore
import com.wangzan101.mika.cap.phone.a11y.PhoneOcr
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.conscrypt.Conscrypt
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.security.PrivateKey
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.security.interfaces.RSAPublicKey
import java.util.zip.ZipInputStream
import javax.net.ssl.SSLContext

/**
 * Run against the optimized, non-debuggable release target on the dedicated QA emulator.
 * These tests exercise production JNI/OCR/update code, not test copies of those libraries.
 * Reports go through instrumentation status: no run-as, debug activity, microphone recording,
 * paid model request, external message, APK download, or installer invocation is required.
 */
@LargeTest
@RunWith(AndroidJUnit4::class)
class OptimizedReleaseInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test(timeout = 120_000)
    fun packagedVoiceModelDecodesSilenceWithNativeVosk() {
        checked("native_vosk_silence") { report ->
            // A fresh private cache directory proves the model really ships in this APK.
            // Do not reuse or modify the user's prepared voice-model directory.
            val root = File(context.cacheDir, "release-voice-qa-${SystemClock.elapsedRealtime()}")
            check(root.mkdirs()) { "Cannot create isolated voice QA directory" }
            var model: Model? = null
            var recognizer: Recognizer? = null
            try {
                val extracted = unpackVoiceModel(root)
                report.put("modelExtractedBytes", extracted)
                assertTrue("The bundled speech model must contain actual weights", extracted > 1_000_000)
                val modelDirectory = File(root, "vosk-model-small-cn-0.22")
                assertTrue(File(modelDirectory, "am/final.mdl").isFile)
                val loaded = Model(modelDirectory.absolutePath).also { model = it }
                val decoder = Recognizer(loaded, 16_000f).also { recognizer = it }
                val silence = ShortArray(1_600)
                repeat(10) { decoder.acceptWaveForm(silence, silence.size) }
                val partial = JSONObject(decoder.partialResult)
                // Use the same wrapper methods as VoiceAudioLoop, so this verifies
                // production-retained JNA entry points without adding test-only APIs.
                val result = JSONObject(decoder.result)
                assertTrue("Native recognizer must return its partial JSON", partial.has("partial"))
                assertTrue("Native recognizer must return its result JSON", result.has("text"))
                assertEquals("Zero PCM must not be interpreted as a spoken command", "", result.getString("text").trim())
                report.put("sampleRate", 16_000).put("pcmSamples", 16_000)
                    .put("jnaExercisedByVosk", true).put("recognizedText", result.getString("text"))
            } finally {
                try { recognizer?.close() } finally {
                    try { model?.close() } finally {
                        check(root.canonicalFile.parentFile == context.cacheDir.canonicalFile)
                        check(root.deleteRecursively()) { "Voice QA cache cleanup failed" }
                    }
                }
            }
        }
    }

    @Test(timeout = 90_000)
    fun productionOcrReadsChineseAndEnglishBitmaps() {
        checked("production_mlkit_chinese_latin") { report ->
            val samples = listOf("中文识别测试" to "中文识别测试", "PANGDU CONTROL 2026" to "PANGDUCONTROL2026")
            val results = JSONArray()
            runBlocking {
                for ((drawn, expected) in samples) {
                    val bitmap = textBitmap(drawn)
                    // PhoneOcr owns and recycles this bitmap after both bundled recognizers finish.
                    val lines = withTimeout(40_000) { PhoneOcr.read(bitmap) }
                    val read = lines.joinToString("\n") { it.text }
                    val normalized = read.replace(Regex("\\s+"), "").uppercase()
                    assertTrue("Production OCR failed to read '$drawn'; got '$read'", normalized.contains(expected))
                    assertTrue("Production OCR must release its bitmap", bitmap.isRecycled)
                    results.put(JSONObject().put("input", drawn).put("recognized", read).put("lineCount", lines.size))
                }
            }
            report.put("samples", results)
        }
    }

    @Test(timeout = 60_000)
    fun optimizedMainActivityRendersAndOfflineHelpSurvivesShrinking() {
        checked("production_ui_and_offline_assets") { report ->
            val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            val launch = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ActivityScenario.launch<MainActivity>(launch).use { scenario ->
                instrumentation.waitForIdleSync()
                val deadline = SystemClock.elapsedRealtime() + 30_000
                var mainVisible = false
                while (SystemClock.elapsedRealtime() < deadline && !mainVisible) {
                    val root = automation.rootInActiveWindow
                    mainVisible = root != null && root.packageName?.toString() == context.packageName &&
                        hasDescription(root, "打开设置")
                    root?.recycle()
                    if (!mainVisible) SystemClock.sleep(100)
                }
                assertTrue("The actual release chat UI must expose its Settings button", mainVisible)
                scenario.onActivity { activity ->
                    assertFalse(activity.isFinishing)
                    assertTrue(activity.window.decorView.isShown)
                    assertTrue(activity.window.decorView.width > 0)
                }
                val frame = automation.takeScreenshot()
                assertNotNull("The production UI must draw a real screen", frame)
                try {
                    report.put("screenWidth", frame!!.width).put("screenHeight", frame.height)
                } finally { frame?.recycle() }
            }
            val html = context.assets.open("help/execution.html").bufferedReader().use { it.readText() }
            assertTrue("Offline setup help must remain complete", html.contains("无线调试") && html.contains("无障碍") && html.contains("</html>"))
            val pet = context.assets.open("petlive/metadata.json").bufferedReader().use { JSONObject(it.readText()) }
            assertTrue("Companion animation metadata must survive asset packaging", pet.length() > 0)
            val image = context.assets.open("petlive/atlas.png").use { android.graphics.BitmapFactory.decodeStream(it) }
            assertNotNull("Companion atlas must remain decodable", image)
            try { assertTrue(image!!.width > 0 && image.height > 0) } finally { image?.recycle() }
            report.put("offlineHelpBytes", html.toByteArray(Charsets.UTF_8).size).put("petAtlasDecoded", true)
        }
    }

    @Test(timeout = 60_000)
    fun productionUpdaterReadsPublicHttpsMetadata() {
        checked("production_update_https") { report ->
            val url = UpdateStore.DEFAULT_FEED_URL
            assertTrue(url.startsWith("https://"))
            val result = runBlocking { withTimeout(40_000) { UpdateClient(context).check(url) } }
            val manifest = result.manifest.toJson()
            assertEquals(context.packageName, manifest.getString("packageName"))
            assertTrue(manifest.getLong("versionCode") > 0)
            assertTrue(manifest.getString("versionName").isNotBlank())
            assertTrue(manifest.getString("apkUrl").startsWith("https://"))
            assertTrue(manifest.getString("sha256").matches(Regex("[a-fA-F0-9]{64}")))
            assertTrue(manifest.getLong("sizeBytes") > 0)
            // A staged release can be newer than the public feed. This is a TLS/parser
            // smoke test, not an assertion that the candidate has already been published.
            report.put("feedUrl", url).put("publicVersionCode", manifest.getLong("versionCode"))
                .put("scope", "public_metadata_only").put("apkDownloaded", false).put("installationRequested", false)
        }
    }

    @Test(timeout = 60_000)
    fun productionAdbCredentialsInitializeTlsAndNativePairingWithoutNetwork() {
        checked("production_adb_crypto_initialization") { report ->
            // Mirror the production provider registration, but preserve an existing
            // provider and remove only a provider installed by this test itself.
            var insertedProvider: Provider? = null
            if (Security.getProvider("Conscrypt") == null) {
                val provider = Conscrypt.newProvider()
                if (Security.insertProviderAt(provider, 1) != -1) insertedProvider = provider
            }
            try {
                // This factory is the real fresh-key branch of WirelessAdb.keys().
                // It has no Context, disk storage or AndroidKeyStore dependency.
                val (pair, certificate) = WirelessAdbCredentials.generate()
                certificate.checkValidity()
                certificate.verify(pair.public)
                assertEquals("RSA", pair.public.algorithm)
                assertEquals(2_048, (pair.public as RSAPublicKey).modulus.bitLength())
                assertArrayEquals(pair.public.encoded, certificate.publicKey.encoded)

                // libadb keeps a process-global SSLContext. Force a fresh init with
                // the temporary identity, then restore both fields in finally so
                // no later production connection can inherit these QA credentials.
                val sslUtils = Class.forName("io.github.muntashirakon.adb.SslUtils")
                val keyPairType = Class.forName("io.github.muntashirakon.adb.KeyPair")
                val cache = sslUtils.getDeclaredField("sslContext").apply { isAccessible = true }
                val custom = sslUtils.getDeclaredField("customConscrypt").apply { isAccessible = true }
                val priorCache = cache.get(null)
                val priorCustom = custom.getBoolean(null)
                try {
                    cache.set(null, null)
                    custom.setBoolean(null, false)
                    val identity = keyPairType.getDeclaredConstructor(PrivateKey::class.java, Certificate::class.java)
                        .apply { isAccessible = true }
                        .newInstance(pair.private, certificate)
                    val getContext = sslUtils.getDeclaredMethod("getSslContext", keyPairType).apply { isAccessible = true }
                    val tls = getContext.invoke(null, identity) as SSLContext
                    assertTrue("libadb must initialize the packaged Conscrypt provider, not silently fall back", custom.getBoolean(null))
                    assertTrue(tls.supportedSSLParameters.protocols.contains("TLSv1.3"))
                    val engine = tls.createSSLEngine().apply { useClientMode = true }
                    assertTrue(engine.supportedProtocols.contains("TLSv1.3"))
                    engine.closeOutbound()
                    report.put("certificateVerified", true).put("rsaBits", 2_048)
                        .put("tlsContextInitialized", true).put("tlsProvider", tls.provider.name)
                } finally {
                    cache.set(null, priorCache)
                    custom.setBoolean(null, priorCustom)
                }
                report.put("nativeSpake2SharedKeyBytes", nativeSpake2Exchange())
                    .put("networkConnected", false).put("persistentKeysAccessed", false)
            } finally {
                insertedProvider?.let { if (Security.getProvider(it.name) === it) Security.removeProvider(it.name) }
            }
        }
    }

    private fun nativeSpake2Exchange(): Int {
        // These are the same production native methods used by libadb PairingAuthCtx.
        // Use reflection solely to cross the separately optimized test APK boundary.
        val contextType = Class.forName("io.github.muntashirakon.crypto.spake2.Spake2Context")
        val roleType = Class.forName("io.github.muntashirakon.crypto.spake2.Spake2Role")
        val aliceRole = roleType.getField("Alice").get(null)
        val bobRole = roleType.getField("Bob").get(null)
        val create = contextType.getConstructor(roleType, ByteArray::class.java, ByteArray::class.java)
        val generate = contextType.getMethod("generateMessage", ByteArray::class.java)
        val process = contextType.getMethod("processMessage", ByteArray::class.java)
        val destroy = contextType.getMethod("destroy")
        val clientName = "adb pair client\u0000".toByteArray(Charsets.US_ASCII)
        val serverName = "adb pair server\u0000".toByteArray(Charsets.US_ASCII)
        val password = "release-qa-local-only".toByteArray(Charsets.US_ASCII)
        var alice: Any? = null
        var bob: Any? = null
        var aliceKey: ByteArray? = null
        var bobKey: ByteArray? = null
        try {
            alice = create.newInstance(aliceRole, clientName, serverName)
            bob = create.newInstance(bobRole, serverName, clientName)
            val fromAlice = generate.invoke(alice, password) as ByteArray
            val fromBob = generate.invoke(bob, password) as ByteArray
            aliceKey = process.invoke(alice, fromBob) as ByteArray
            bobKey = process.invoke(bob, fromAlice) as ByteArray
            assertTrue("Native SPAKE2 must derive a real key", aliceKey.size >= 32 && aliceKey.any { it != 0.toByte() })
            assertArrayEquals("Both native SPAKE2 roles must agree", aliceKey, bobKey)
            return aliceKey.size
        } finally {
            try { bob?.let { destroy.invoke(it) } } finally {
                try { alice?.let { destroy.invoke(it) } } finally {
                    aliceKey?.fill(0)
                    bobKey?.fill(0)
                    password.fill(0)
                }
            }
        }
    }

    private fun checked(name: String, block: (JSONObject) -> Unit) {
        val started = SystemClock.elapsedRealtime()
        val report = JSONObject().put("test", name).put("packageName", context.packageName).put("passed", false)
        try {
            assertEquals("This suite must exercise a non-debuggable target", 0,
                context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE)
            block(report)
            report.put("passed", true)
        } catch (error: Throwable) {
            report.put("errorType", error.javaClass.name).put("error", error.message.orEmpty())
            throw error
        } finally {
            report.put("durationMillis", SystemClock.elapsedRealtime() - started)
            instrumentation.sendStatus(0, Bundle().apply { putString("optimized_release_report", report.toString()) })
        }
    }

    private fun unpackVoiceModel(root: File): Long {
        var bytes = 0L
        val prefix = root.canonicalPath + File.separator
        ZipInputStream(context.assets.open("voice/vosk-model-small-cn-0.22.zip")).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                check(!Thread.currentThread().isInterrupted) { "Voice extraction interrupted" }
                val out = File(root, entry.name).canonicalFile
                check(out.path.startsWith(prefix)) { "Voice model entry escaped its QA directory" }
                if (entry.isDirectory) out.mkdirs() else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { output ->
                        val buffer = ByteArray(16_384)
                        var count = zip.read(buffer)
                        while (count > 0) {
                            bytes += count
                            check(bytes < 250_000_000) { "Voice model exceeded extraction budget" }
                            output.write(buffer, 0, count)
                            count = zip.read(buffer)
                        }
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return bytes
    }

    private fun textBitmap(text: String): Bitmap = Bitmap.createBitmap(1_440, 360, Bitmap.Config.ARGB_8888).also { bitmap ->
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 68f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        canvas.drawText(text, 64f, 175f, paint)
    }

    @Suppress("DEPRECATION")
    private fun hasDescription(node: AccessibilityNodeInfo, description: String): Boolean {
        if (node.contentDescription?.toString() == description) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            try { if (hasDescription(child, description)) return true } finally { child.recycle() }
        }
        return false
    }
}
