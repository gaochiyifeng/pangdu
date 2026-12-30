package cn.pocket.assistant.execution

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import cn.pocket.assistant.storage.ScopedFiles
import com.wangzan101.mika.cap.phone.PhoneServices
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.conscrypt.Conscrypt
import java.io.File
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Security
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class WirelessAdb(private val app: Context, private val backends: ExecutionBackends) {
    private var manager: AbsAdbConnectionManager? = null
    private val activation = Mutex()
    @Synchronized private fun connection(): AbsAdbConnectionManager {
        manager?.let { return it }
        if (Security.getProvider("Conscrypt") == null) Security.insertProviderAt(Conscrypt.newProvider(), 1)
        val (privateKey, certificate) = keys()
        return object : AbsAdbConnectionManager() {
            override fun getPrivateKey(): PrivateKey = privateKey
            override fun getCertificate(): Certificate = certificate
            override fun getDeviceName() = "Pangdu"
        }.apply { setApi(Build.VERSION.SDK_INT); setHostAddress("127.0.0.1"); setTimeout(12, TimeUnit.SECONDS); setThrowOnUnauthorised(true) }.also { manager = it }
    }
    suspend fun pair(port: Int, code: String) = runInterruptible(Dispatchers.IO) {
        require(port in 1..65535 && code.matches(Regex("[0-9]{6}"))) { "填写系统显示的配对端口和6位配对码。" }
        check(connection().pair("127.0.0.1", port, code)) { "配对未成功，请检查端口、配对码和无线调试。" }
        backends.report("adb", "配对成功，请填写无线调试主页面的连接端口")
    }
    suspend fun activate(port: Int): Unit = activation.withLock {
        require(port in 1..65535) { "填写无线调试主页面的连接端口。" }
        backends.disconnect("adb")
        val c = withContext(Dispatchers.IO) { connection() }
        try {
            runInterruptible(Dispatchers.IO) {
                if (!c.isConnected) check(c.connect("127.0.0.1", port)) { "连接失败，请重新配对或检查连接端口。" }
                val command = activationCommand()
                c.openStream("shell:$command").use { stream -> stream.openInputStream().use { it.readBytes() } }
            }
            awaitBinder()
            backends.report("adb", "受控服务已连接，ADB连接已关闭")
        } catch (failure: Throwable) {
            backends.disconnect("adb")
            throw failure
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { runCatching { c.disconnect() } }
        }
    }

    /** Settings-only activation. It never grants AI shell/file scopes or exposes helper.runCommand as a tool. */
    suspend fun activateFromMika(): Unit = activation.withLock {
        val phone = PhoneServices.of(app)
        val helper = phone.hub.shell.value ?: error("请先在手机控制中连接内置助手，再启用后台终端。")
        val identity = withContext(Dispatchers.IO) { helper.identity() }
        require(identity != null && identity.size >= 2 && identity[0] == 2000 && identity[1] > 0) {
            "手机助手不是已验证的 ADB Shell；已有 Root 请使用独立 Root 后端。"
        }
        check(phone.hub.shell.value === helper && helper.asBinder().isBinderAlive) { "手机助手连接已变化，请重新连接。" }
        if (backends.state.value.any { it.id == "adb" && it.connected && it.uid == 2000 } && ExecutionHandoffHub.endpoint?.isBinderAlive == true) {
            backends.report("adb", "后台终端已连接 · 复用手机助手")
            return@withLock
        }
        backends.disconnect("adb")
        backends.report("adb", "正在复用手机助手启动受控终端")
        try {
            runInterruptible(Dispatchers.IO) {
                check(phone.hub.shell.value === helper) { "手机助手连接已变化，请重试。" }
                // This fixed same-APK bootstrap is the only command this entry can issue.
                val result = helper.runCommand(activationCommand())
                check(result != null && result.getInt("exitCode", -1) == 0) { "受控终端启动失败，请重新连接手机助手。" }
            }
            awaitBinder()
            backends.report("adb", "后台终端已连接 · 无需重复配对")
        } catch (failure: Throwable) {
            backends.disconnect("adb")
            throw failure
        }
    }

    /** Both activation routes use identical nonce, installed-APK hash and Binder UID verification. */
    private fun activationCommand(): String {
        val nonce = ExecutionHandoffHub.prepare(app)
        val apk = app.applicationInfo.sourceDir
        val hash = ScopedFiles.hash(File(apk))
        return "CLASSPATH=${quote(apk)} /system/bin/app_process /system/bin cn.pocket.assistant.execution.ExecutionAdbMain " +
            listOf(app.packageName, app.applicationInfo.uid.toString(), nonce, hash).joinToString(" ") { quote(it) } +
            " >/dev/null 2>&1 </dev/null &"
    }

    private suspend fun awaitBinder() {
        val accepted = withTimeoutOrNull(10_000) {
            backends.state.first { rows -> rows.any { it.id == "adb" && it.connected && it.uid == 2000 } }
        }
        check(accepted != null && ExecutionHandoffHub.endpoint?.isBinderAlive == true) {
            "受控服务启动或身份校验失败；未开放增强权限。"
        }
    }
    fun close() { runCatching { manager?.close() }; manager = null }
    private fun keys(): Pair<PrivateKey, Certificate> {
        val file = AtomicFile(File(app.noBackupFilesDir, "execution-adb-key.bin"))
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "pangdu.execution.adb.v9"
        val wrap = (keyStore.getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
        if (file.baseFile.exists()) {
            val encrypted = file.readFully()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, wrap, GCMParameterSpec(128, encrypted.copyOfRange(0, 12))) }
            val bytes = cipher.doFinal(encrypted.copyOfRange(12, encrypted.size))
            val input = java.io.DataInputStream(bytes.inputStream())
            val keySize = input.readInt(); require(keySize in 1..8192)
            val keyBytes = ByteArray(keySize).also { input.readFully(it) }
            return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyBytes)) to CertificateFactory.getInstance("X.509").generateCertificate(input)
        }
        val (pair, cert) = WirelessAdbCredentials.generate()
        val raw = java.io.ByteArrayOutputStream().apply { java.io.DataOutputStream(this).use { it.writeInt(pair.private.encoded.size); it.write(pair.private.encoded); it.write(cert.encoded) } }.toByteArray()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, wrap) }
        var out: java.io.FileOutputStream? = null
        try { out = file.startWrite(); out.write(cipher.iv + cipher.doFinal(raw)); file.finishWrite(out) }
        catch (e: Exception) { if (out != null) file.failWrite(out); throw e }
        return pair.private to cert
    }
    companion object { private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'" }
}
