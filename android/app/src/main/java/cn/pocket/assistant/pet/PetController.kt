package cn.pocket.assistant.pet

import android.content.Context
import android.content.Intent
import android.content.ComponentName
import android.app.WallpaperManager
import android.net.Uri
import android.provider.Settings

object PetController {
    const val ACTION_OPEN_VOICE = "cn.pocket.assistant.OPEN_VOICE"
    const val ACTION_OPEN_SETTINGS = "cn.pocket.assistant.OPEN_PET_SETTINGS"
    const val EXTRA_OPEN_VOICE = "pangdu_open_voice"
    internal val sessions = PetOverlaySession()
    val running: Boolean get() = PetOverlayService.instance?.active == true
    fun hasOverlayPermission(context: Context) = Settings.canDrawOverlays(context)
    fun requestOverlayPermission(context: Context) {
        context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    /** Start only from a user-visible Activity following a user's enable action. */
    fun start(context: Context) {
        require(hasOverlayPermission(context)) { "请先开启胖嘟悬浮窗权限。" }
        if (running) return
        PetPreferences(context).surfaceMode = "overlay"
        val token = sessions.begin()
        try {
            val intent = Intent(context, PetOverlayService::class.java)
                .setAction(PetOverlaySession.START).setIdentifier(token)
            checkNotNull(context.startForegroundService(intent)) { "无法启动桌面宠物。" }
        } catch (failure: Exception) {
            sessions.end(token)
            throw failure
        }
    }
    fun stop(context: Context) {
        sessions.cancel()
        context.stopService(Intent(context, PetOverlayService::class.java))
    }
    fun refresh(context: Context) { PetOverlayService.instance?.refresh() }
    fun setTaskActive(context: Context, active: Boolean) { PetOverlayService.instance?.setTaskActive(active) }
    /** T20-12: Dispatch task/parcel/reminder events to the active desktop pet. */
    fun notifyEvent(event: String, message: String? = null) {
        PetOverlayService.instance?.onExternalEvent(event, message)
    }
    fun wallpaperIntent(context: Context) = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
        .putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, ComponentName(context, PetWallpaperService::class.java))
    fun isWallpaperActive(context: Context): Boolean = runCatching {
        WallpaperManager.getInstance(context).wallpaperInfo?.component == ComponentName(context, PetWallpaperService::class.java)
    }.getOrDefault(false)
    fun chatIntent(context: Context, voice: Boolean = true) = Intent().setClassName(context.packageName, PetLaunchPolicy.ENTRY)
        .setAction(if (voice) ACTION_OPEN_VOICE else Intent.ACTION_MAIN)
        .putExtra(EXTRA_OPEN_VOICE, voice).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
}
