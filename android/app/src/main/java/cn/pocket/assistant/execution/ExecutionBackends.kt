package cn.pocket.assistant.execution

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import com.topjohnwu.superuser.ipc.RootService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.util.concurrent.ConcurrentHashMap

data class BackendStatus(val id: String, val label: String, val connected: Boolean = false, val uid: Int? = null, val message: String = "未连接")

class ExecutionBackends(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val binders = ConcurrentHashMap<String, IBinder>()
    private val _state = MutableStateFlow(listOf(
        BackendStatus("local", "普通模式", true, android.os.Process.myUid(), "工作区与授权目录可用"),
        BackendStatus("adb", "无线 ADB"), BackendStatus("shizuku", "Shizuku"), BackendStatus("root", "已有 Root")
    ))
    val state = _state.asStateFlow()
    private val shizukuArgs = Shizuku.UserServiceArgs(ComponentName(app, ExecutionUserService::class.java))
        .daemon(false).processNameSuffix("execution").version(cn.pocket.assistant.BuildConfig.VERSION_CODE).debuggable(false)
    private val shizukuConnection = connection("shizuku")
    private val rootConnection = connection("root")
    init {
        Shizuku.addBinderReceivedListenerSticky { refreshShizuku() }
        Shizuku.addBinderDeadListener { disconnectState("shizuku", "服务已停止，请重新启动Shizuku") }
        Shizuku.addRequestPermissionResultListener { code, grant ->
            if (code == 9009) { if (grant == PackageManager.PERMISSION_GRANTED) connectShizuku() else disconnectState("shizuku", "用户未授权") }
        }
        ExecutionHandoffHub.onConnected = { binder -> attach("adb", binder) }
    }
    @Synchronized private fun update(id: String, transform: (BackendStatus) -> BackendStatus) {
        _state.value = _state.value.map { if (it.id == id) transform(it) else it }
    }
    fun report(id: String, text: String) = update(id) { it.copy(message = text) }
    fun refreshShizuku() {
        if (!Shizuku.pingBinder()) { disconnectState("shizuku", "请安装并启动Shizuku，再授权胖嘟"); return }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) report("shizuku", "Shizuku已运行，等待授权")
        else if (!binders.containsKey("shizuku")) report("shizuku", "已授权，点击连接")
    }
    fun connectShizuku() {
        check(Shizuku.pingBinder()) { "请先安装并启动Shizuku。" }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) { Shizuku.requestPermission(9009); return }
        report("shizuku", "正在绑定受控服务")
        Shizuku.bindUserService(shizukuArgs, shizukuConnection)
    }
    fun connectRoot() {
        report("root", "等待已有Root授权与服务连接")
        RootService.bind(Intent(app, ExecutionRootService::class.java), rootConnection)
        main.postDelayed({ if (!binders.containsKey("root")) disconnectState("root", "未连接：设备可能未Root或授权被拒绝，可重新尝试") }, 20_000)
    }
    private fun connection(id: String) = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) { attach(id, service) }
        override fun onServiceDisconnected(name: ComponentName) { disconnectState(id, "连接中断，请重新连接") }
        override fun onBindingDied(name: ComponentName) { disconnectState(id, "绑定已失效") }
        override fun onNullBinding(name: ComponentName) { disconnectState(id, "服务未提供执行接口") }
    }
    fun attach(id: String, binder: IBinder) {
        try {
            val identity = ExecutionBinder.call(binder, JSONObject().put("operation", "identity"))
            val uid = identity.getInt("uid")
            require(identity.getInt("version") == 1 && if (id == "root") uid == 0 else uid in setOf(0, 2000)) { "执行身份或服务版本不匹配。" }
            binder.linkToDeath({ disconnectState(id, "服务已退出") }, 0)
            binders[id] = binder
            update(id) { it.copy(connected = true, uid = uid, message = "已核验 · UID $uid") }
        } catch (e: Exception) { disconnectState(id, e.message ?: "身份自检失败") }
    }
    fun call(id: String, request: JSONObject): JSONObject {
        if (id == "shizuku" && (!Shizuku.pingBinder() || Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED)) {
            disconnectState(id, "Shizuku授权已失效"); error("Shizuku授权已失效。")
        }
        val binder = binders[id] ?: error("${state.value.firstOrNull { it.id == id }?.label ?: id}未连接。")
        return try { ExecutionBinder.call(binder, request) }
        catch (e: android.os.RemoteException) { disconnectState(id, "执行服务断连"); throw e }
    }
    fun disconnect(id: String) {
        when (id) {
            "shizuku" -> runCatching { Shizuku.unbindUserService(shizukuArgs, shizukuConnection, true) }
            "root" -> runCatching { RootService.unbind(rootConnection) }
            "adb" -> ExecutionHandoffHub.detach()
        }
        disconnectState(id, "已断开")
    }
    private fun disconnectState(id: String, message: String) {
        binders.remove(id)?.let { runCatching { ExecutionBinder.call(it, JSONObject().put("operation", "shutdown")) } }
        update(id) { it.copy(connected = false, uid = null, message = message) }
    }
}
