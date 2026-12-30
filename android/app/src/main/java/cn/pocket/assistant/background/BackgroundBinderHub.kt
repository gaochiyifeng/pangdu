package cn.pocket.assistant.background

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.util.AtomicFile
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom

/** One process-wide landing point; independent of Activity and ViewModel initialization. */
internal object BackgroundBinderHub {
    private data class Session(val binder: IBinder, val activationToken: String)
    @Volatile private var session: Session? = null
    private val appLifeToken = Binder()

    fun configFile(context: Context) = File(context.noBackupFilesDir, "pangdu-background-bridge.json")
    fun readConfig(context: Context): JSONObject {
        val file = configFile(context)
        if (!file.isFile || file.length() !in 1..16_384)
            throw BackgroundBridgeException("not_activated", "请先通过已授权的 ADB 激活后台助手。")
        return try { JSONObject(AtomicFile(file).openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }) }
        catch (_: Exception) { throw BackgroundBridgeException("invalid_activation", "后台助手配对信息损坏，请重新激活。") }
    }

    fun current(config: JSONObject): IBinder? = session?.takeIf {
        BackgroundHandoffRules.equal(it.activationToken, config.optString("token")) && it.binder.isBinderAlive
    }?.binder

    @Synchronized fun forget() { session = null }

    @Synchronized fun offer(context: Context, extras: Bundle?, callingUid: Int, callingPid: Int): Bundle {
        // Reject before reading App-private activation or invoking any untrusted Binder.
        if (callingUid != 2000 || callingPid <= 0) return rejected("caller_not_shell")
        val config = try { readConfig(context) } catch (_: Exception) { return rejected("not_activated") }
        val binder = extras?.getBinder("binder")
        val claim = BackgroundHandoffRules.Claim(callingUid, callingPid,
            extras?.getInt("uid", -1) ?: -1, extras?.getInt("pid", -1) ?: -1,
            extras?.getString("appApk"), extras?.getString("helperCode"), extras?.getString("nonce"), binder != null)
        val apk = context.applicationInfo.sourceDir
        val sha = try { sha256(File(apk)) } catch (_: Exception) { return rejected("app_code_unreadable") }
        val identity = BackgroundHandoffRules.AppIdentity(Process.myUid(), context.packageName, apk, sha)
        BackgroundHandoffRules.reject(config, identity, claim)?.let { return rejected(it) }
        val ids = try { BackgroundBinderContract.identity(requireNotNull(binder)) } catch (_: Exception) { null }
        if (!BackgroundHandoffRules.binderIdentityMatches(ids, claim)) return rejected("binder_identity_mismatch")
        val next = ByteArray(32).also { SecureRandom().nextBytes(it) }
            .let { Base64.encodeToString(it, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING) }
        val candidate = Session(requireNotNull(binder), config.getString("token"))
        try { binder.linkToDeath({ synchronized(this) { if (session === candidate) session = null } }, 0) }
        catch (_: Exception) { return rejected("binder_dead") }
        val storage = AtomicFile(configFile(context))
        var output: java.io.FileOutputStream? = null
        try {
            output = storage.startWrite()
            output.write(config.put("handoffNonce", next).toString().toByteArray(Charsets.UTF_8))
            storage.finishWrite(output)
        } catch (_: Exception) {
            output?.let { storage.failWrite(it) }
            return rejected("activation_persist_failed")
        }
        session = candidate
        return Bundle().apply { putBoolean("accepted", true); putString("nextNonce", next); putBinder("appToken", appLifeToken) }
    }

    private fun rejected(code: String) = Bundle().apply { putBoolean("accepted", false); putString("reason", code) }
    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream -> val block = ByteArray(64 * 1024); while (true) { val n = stream.read(block); if (n < 0) break; digest.update(block, 0, n) } }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
