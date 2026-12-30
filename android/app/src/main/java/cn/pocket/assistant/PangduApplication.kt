package cn.pocket.assistant

import android.app.Application
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

// Fixed stage names only. Time is relative to process start, including provider startup.
internal enum class StartupStage {
    APP_START, APP_READY, PHONE_READY, PHONE_FAILED, UPDATES_READY, UPDATES_FAILED,
    ACTIVITY_START, CONTENT_SET, VM_START, VM_READY, STORE_READ, MIGRATED, RESTORE_READY, DATA_READY,
    LOAD_FAILED, MEMORY_MIGRATION_FAILED, DAILY_DONE, DAILY_FAILED, FIRST_FRAME, CHAT_READY;

    fun mark() {
        if (BuildConfig.STARTUP_TIMING) {
            val elapsed = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()
            Log.d("PangduStartup", "stage=$name elapsedMs=$elapsed")
        }
    }
}

/** One local task engine survives Activity recreation; foreground services keep active work visible. */
class PangduApplication : Application(), androidx.work.Configuration.Provider {
    // Reconcile from the IO job below. Workers can also start the process without an Activity.
    override val workManagerConfiguration by lazy { androidx.work.Configuration.Builder().build() }

    val assistant: AssistantViewModel by lazy {
        if (BuildConfig.STARTUP_TIMING) StartupStage.VM_START.mark()
        AssistantViewModel(this).also { if (BuildConfig.STARTUP_TIMING) StartupStage.VM_READY.mark() }
    }

    override fun onCreate() {
        if (BuildConfig.STARTUP_TIMING) StartupStage.APP_START.mark()
        super.onCreate()
        // Initialize physical-network VPN-bypass binder & relay auth ticket manager in BOTH main and :viewer processes!
        cn.pocket.assistant.stream.StreamNetworkUtils.init(this)
        cn.pocket.assistant.updates.PortalRelayTicketManager.init(this)
        // Never start phone control, AI or update jobs in the disposable viewer process.
        if (BuildConfig.NATIVE_VIEWER && Application.getProcessName() == packageName + ":viewer") return
        cn.pocket.assistant.integrations.feishu.FeishuGatewayController.messageHandler = { task ->
            assistant.handleFeishuMessage(task.connectionId, task.senderOpenId, task.text, task.allowPhoneControl)
        }
        cn.pocket.assistant.integrations.weixin.WeixinGatewayController.messageHandler = { task ->
            assistant.handleChannelMessage("weixin", task.connectionId, task.senderId, task.text, task.allowPhoneControl)
        }
        // Both jobs belong to the process, independent of activity navigation.
        val startup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        startup.launch {
            try {
                startPhoneController()
                if (BuildConfig.STARTUP_TIMING) StartupStage.PHONE_READY.mark()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (BuildConfig.STARTUP_TIMING) StartupStage.PHONE_FAILED.mark() }
        }
        startup.launch {
            try {
                cn.pocket.assistant.updates.UpdateScheduler.reconcile(this@PangduApplication)
                if (BuildConfig.STARTUP_TIMING) StartupStage.UPDATES_READY.mark()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (BuildConfig.STARTUP_TIMING) StartupStage.UPDATES_FAILED.mark() }
        }
        if (BuildConfig.STARTUP_TIMING) StartupStage.APP_READY.mark()
    }

    private fun startPhoneController() {
        // PhoneServices rejects events by default until this authorization policy is installed.
        cn.pocket.assistant.device.AccessSwitchHistory.register(this)
        val devicePolicy = cn.pocket.assistant.device.DeviceTools(this)
        var installedPackages = emptySet<String>()
        var packagesReadAt = 0L
        val phoneEvents = com.wangzan101.mika.core.access.AppAccessPolicy {
            val configured = devicePolicy.configuredPolicies
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - packagesReadAt > 5000 || installedPackages.isEmpty()) {
                installedPackages = devicePolicy.listLaunchableApps().map { it.packageName }.toSet(); packagesReadAt = now
            }
            val blocked = installedPackages.filterTo(mutableSetOf()) { pkg ->
                val policy = configured[pkg]
                policy == null || !policy.read || policy.decision == cn.pocket.assistant.device.AppDecision.DENY ||
                    cn.pocket.assistant.device.DeviceSafety.isFinancialPackage(pkg)
            }
            blocked.add(packageName)
            com.wangzan101.mika.core.access.AppAccessState(blocked = blocked, available = configured.isNotEmpty())
        }
        cn.pocket.assistant.mika.PangduPhoneController.get(this).start(phoneEvents)
    }
}
