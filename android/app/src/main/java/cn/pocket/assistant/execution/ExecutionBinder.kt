package cn.pocket.assistant.execution

import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import cn.pocket.assistant.storage.ScopedFiles
import cn.pocket.assistant.storage.SecureScopedFiles
import com.topjohnwu.superuser.ipc.RootService
import org.json.JSONObject
import java.io.File

/** This interface is handed only to the verified application UID, never exported as a socket. */
open class ExecutionBinder(private val ownerUid: Int) : Binder(), AutoCloseable {
    private val jobs = ProcessJobs()
    private val files = FileTaskJobs()
    @Volatile var closed = false
        private set
    init { attachInterface(null, DESCRIPTOR) }
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == INTERFACE_TRANSACTION) { reply?.writeString(DESCRIPTOR); return true }
        if (code == 16777115) { // Shizuku lifecycle hook; ordinary apps cannot obtain this Binder.
            if (getCallingUid() !in setOf(ownerUid, 0, 2000)) throw SecurityException("调用者未授权。")
            close(); kotlin.system.exitProcess(0)
        }
        if (code != REQUEST) return super.onTransact(code, data, reply, flags)
        require(getCallingUid() == ownerUid) { "调用者不是已授权的胖嘟安装。" }
        data.enforceInterface(DESCRIPTOR)
        val raw = data.readString() ?: error("空请求。")
        if (android.os.Build.VERSION.SDK_INT >= 33) data.enforceNoDataAvail()
        require(raw.length <= 100_000) { "请求过大。" }
        val result = try { dispatch(JSONObject(raw)).put("ok", true) }
            catch (e: Exception) { JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName) }
        val encoded = result.toString()
        val bounded = if (encoded.length <= 150_000) encoded else JSONObject().put("ok", false).put("error", "结果过大，请缩小文件搜索范围。").toString()
        reply?.writeNoException(); reply?.writeString(bounded); return true
    }
    fun dispatch(request: JSONObject): JSONObject {
        check(!closed) { "执行服务已关闭。" }
        return when (request.getString("operation")) {
        "identity" -> JSONObject().put("uid", Process.myUid()).put("pid", Process.myPid()).put("version", 1)
        "start" -> jobs.start(request.getString("command"), File(request.optString("directory", "/data/local/tmp")), request.optLong("timeout_ms", 60_000))
        "status" -> jobs.status(request.getString("task_id"))
        "cancel" -> jobs.cancel(request.getString("task_id"))
        "shutdown" -> { close(); JSONObject().put("stopped", true) }
        "file_scope" -> SecureScopedFiles.identity(File(request.getString("scope_root")))
        "file" -> SecureScopedFiles.execute(File(request.getString("scope_root")), request.getJSONObject("request"), request.getString("expected_root_key"))
        "file_start" -> files.start(request.getString("scope_root"), request.getString("expected_root_key"), request.getJSONObject("request"))
        "file_status" -> files.status(request.getString("task_id"))
        "file_cancel" -> files.cancel(request.getString("task_id"))
        else -> error("不支持的执行操作。")
        }
    }
    override fun close() { closed = true; jobs.close(); files.close() }
    companion object {
        const val DESCRIPTOR = "cn.pocket.assistant.execution.v1"
        const val REQUEST = IBinder.FIRST_CALL_TRANSACTION
        fun call(binder: IBinder, request: JSONObject): JSONObject {
            val data = Parcel.obtain(); val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR); data.writeString(request.toString())
                check(binder.transact(REQUEST, data, reply, 0)) { "增强服务协议不匹配。" }
                reply.readException()
                val result = JSONObject(reply.readString() ?: error("增强服务返回空结果。"))
                check(result.optBoolean("ok")) { result.optString("error", "增强执行失败。") }
                return result
            } finally { data.recycle(); reply.recycle() }
        }
    }
}

class ExecutionUserService(context: Context) : ExecutionBinder(context.applicationInfo.uid)

class ExecutionRootService : RootService() {
    private var endpoint: ExecutionBinder? = null
    override fun onBind(intent: Intent): IBinder = ExecutionBinder(applicationInfo.uid).also { endpoint = it }
    override fun onDestroy() { endpoint?.close(); endpoint = null; super.onDestroy() }
}
