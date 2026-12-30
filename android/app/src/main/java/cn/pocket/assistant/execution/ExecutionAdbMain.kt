package cn.pocket.assistant.execution

import android.content.AttributionSource
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.ProviderInfo
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import cn.pocket.assistant.storage.ScopedFiles
import java.io.File

/** Loaded from the currently installed APK by app_process after explicit wireless ADB authorization. */
object ExecutionAdbMain {
    @JvmStatic fun main(args: Array<String>) {
        require(Process.myUid() == 2000 && args.size == 4) { "需要经过授权的ADB Shell。" }
        val (packageName, uidText, nonce, expectedHash) = args
        require(packageName.matches(Regex("[A-Za-z][A-Za-z0-9_.]+")) && nonce.matches(Regex("[a-f0-9]{64}")))
        val appUid = uidText.toInt(); require(appUid >= 10_000)
        val apk = System.getProperty("java.class.path") ?: error("缺少APK路径。")
        require(ScopedFiles.hash(File(apk)) == expectedHash) { "安装文件摘要不匹配。" }
        Looper.prepareMainLooper()
        val thread = Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null)
        val context = thread.javaClass.getMethod("getSystemContext").invoke(thread) as Context
        val installed = context.packageManager.getApplicationInfo(packageName, 0)
        require(installed.uid == appUid && installed.sourceDir == apk && installed.flags and ApplicationInfo.FLAG_STOPPED == 0)
        val endpoint = ExecutionBinder(appUid)
        val authority = "$packageName.execution"
        val manager = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
        val holderToken = Binder()
        val holder = manager.javaClass.getMethod("getContentProviderExternal", String::class.java, Int::class.javaPrimitiveType, IBinder::class.java, String::class.java)
            .invoke(manager, authority, appUid / 100000, holderToken, "PangduExecution") ?: error("无法取得胖嘟执行入口。")
        try {
            val info = holder.javaClass.getField("info").get(holder) as ProviderInfo
            require(info.packageName == packageName && info.applicationInfo.uid == appUid)
            val provider = holder.javaClass.getField("provider").get(holder)
            val method = provider.javaClass.methods.first { it.name == "call" && it.parameterTypes.size == 5 && it.parameterTypes[0] == AttributionSource::class.java }
            val extra = Bundle().apply { putBinder("binder", endpoint); putString("nonce", nonce); putString("apk", apk) }
            val caller = AttributionSource.Builder(2000).setPackageName("com.android.shell").build()
            val response = method.invoke(provider, caller, authority, "attach", null, extra) as? Bundle
            require(response?.getBoolean("accepted") == true) { "胖嘟拒绝了激活，请在App内重试。" }
            val life = response.getBinder("app_life") ?: error("缺少客户端生命期。")
            life.linkToDeath({ endpoint.close(); kotlin.system.exitProcess(0) }, 0)
        } finally {
            manager.javaClass.getMethod("removeContentProviderExternalAsUser", String::class.java, IBinder::class.java, Int::class.javaPrimitiveType)
                .invoke(manager, authority, holderToken, appUid / 100000)
        }
        val handler = Handler(Looper.getMainLooper())
        handler.post(object : Runnable { override fun run() {
            if (endpoint.closed) kotlin.system.exitProcess(0)
            handler.postDelayed(this, 2000)
        } })
        Looper.loop()
    }
}
