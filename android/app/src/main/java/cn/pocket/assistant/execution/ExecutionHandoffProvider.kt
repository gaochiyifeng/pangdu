package cn.pocket.assistant.execution

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom

internal object ExecutionHandoffHub {
    private data class Pending(val nonce: String, val apk: String, val expires: Long)
    @Volatile private var pending: Pending? = null
    @Volatile var endpoint: IBinder? = null
        private set
    var onConnected: ((IBinder) -> Unit)? = null
    private val life = Binder()
    fun prepare(app: Context): String {
        val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        pending = Pending(nonce, app.applicationInfo.sourceDir, System.currentTimeMillis() + 45_000)
        return nonce
    }
    @Synchronized fun accept(app: Context, extras: Bundle, uid: Int, pid: Int): Bundle {
        val expected = pending ?: error("没有等待中的本机激活。")
        require(uid == 2000 && pid > 0 && expected.expires >= System.currentTimeMillis())
        require(expected.apk == app.applicationInfo.sourceDir && expected.apk == extras.getString("apk"))
        require(MessageDigest.isEqual(expected.nonce.toByteArray(), extras.getString("nonce").orEmpty().toByteArray()))
        val binder = extras.getBinder("binder") ?: error("缺少执行接口。")
        val identity = ExecutionBinder.call(binder, JSONObject().put("operation", "identity"))
        require(identity.getInt("uid") == uid && identity.getInt("pid") == pid && identity.getInt("version") == 1)
        pending = null
        endpoint?.let { runCatching { ExecutionBinder.call(it, JSONObject().put("operation", "shutdown")) } }
        endpoint = binder; onConnected?.invoke(binder)
        return Bundle().apply { putBoolean("accepted", true); putBinder("app_life", life) }
    }
    fun detach() { pending = null; endpoint?.let { runCatching { ExecutionBinder.call(it, JSONObject().put("operation", "shutdown")) } }; endpoint = null }
}

class ExecutionHandoffProvider : ContentProvider() {
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != "attach" || extras == null) return null
        return try { ExecutionHandoffHub.accept(requireNotNull(context), extras, Binder.getCallingUid(), Binder.getCallingPid()) }
        catch (_: Exception) { Bundle().apply { putBoolean("accepted", false) } }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
