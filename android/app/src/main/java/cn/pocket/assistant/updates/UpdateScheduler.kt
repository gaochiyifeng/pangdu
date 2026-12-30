package cn.pocket.assistant.updates

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import cn.pocket.assistant.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

object UpdateScheduler {
    const val WORK_NAME = "pangdu_daily_public_update_check"
    const val OPEN_PAGE_EXTRA = "pangdu_open_page"
    fun reconcile(context: Context) {
        val app = context.applicationContext
        val configuration = UpdateStore(app).configuration()
        val manager = WorkManager.getInstance(app)
        if (!configuration.automatic || configuration.feedUrl.isBlank() || runCatching { UpdateClient.validateFeedUrl(configuration.feedUrl) }.isFailure) {
            manager.cancelUniqueWork(WORK_NAME); return
        }
        val work = PeriodicWorkRequestBuilder<UpdateCheckWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(24, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .addTag(WORK_NAME).build()
        // UPDATE retains an existing periodic schedule's enqueue time; opening the app must not postpone it.
        manager.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, work)
    }
}

class UpdateCheckWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        DailyUpdateCheck(UpdateStore(applicationContext), { UpdateClient(applicationContext).check(it) }, {
            UpdateNotifications.send(applicationContext, it)
        }).run()
        Result.success()
    }
}

/** The worker and deterministic tests share the exact same configuration, result and reminder gate. */
internal class DailyUpdateCheck(
    private val store: UpdateStore,
    private val check: suspend (String) -> UpdateCheck,
    private val notify: (UpdateManifest) -> UpdateNotificationResult
) {
    suspend fun run() {
        val config = store.configuration()
        if (!config.automatic || config.feedUrl.isBlank()) return
        try {
            val result = check(config.feedUrl)
            if (!store.record(config, result)) return
            if (result.available) store.notifyOnce(config, result.manifest) { notify(result.manifest) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: UpdateException) {
            store.record(config, null, error.message ?: "自动检查暂未完成")
            // The next daily run remains scheduled; no rapid retry or automatic download loop.
        } catch (_: Exception) {
            store.record(config, null, "自动检查暂未完成，请在软件更新页重试")
        }
    }
}

internal enum class UpdateNotificationResult { POSTED, DISABLED, FAILED }
internal object UpdateNotifications {
    private const val CHANNEL = "pangdu_software_updates"
    private const val ID = 6001
    fun enabled(context: Context): Boolean = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
        NotificationManagerCompat.from(context).areNotificationsEnabled() &&
        context.getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    fun send(context: Context, manifest: UpdateManifest): UpdateNotificationResult {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "软件更新", NotificationManager.IMPORTANCE_DEFAULT))
        if (!enabled(context)) return UpdateNotificationResult.DISABLED
        return try {
            val open = Intent(context, MainActivity::class.java).putExtra(UpdateScheduler.OPEN_PAGE_EXTRA, "updates")
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val pending = PendingIntent.getActivity(context, ID, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            manager.notify(ID, NotificationCompat.Builder(context, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("胖嘟有新版本 ${manifest.versionName}")
                .setContentText("点此查看更新，由你选择下载并确认安装。")
                .setContentIntent(pending).setAutoCancel(true).build())
            UpdateNotificationResult.POSTED
        } catch (_: Exception) { UpdateNotificationResult.FAILED }
    }
}
