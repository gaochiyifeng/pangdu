package cn.pocket.assistant.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.RemoteViews
import cn.pocket.assistant.MainActivity
import cn.pocket.assistant.R
import cn.pocket.assistant.pet.PetController
import cn.pocket.assistant.pet.PetPreferences

/**
 * T70-04: Desktop AppWidget ("问胖嘟" input bar + latest reply preview).
 */
class PangduAppWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val lastReply = getLastReplySnippet(context)
        for (widgetId in appWidgetIds) {
            updateSingleWidget(context, appWidgetManager, widgetId, lastReply)
        }
    }

    companion object {
        private const val PREFS_NAME = "pangdu_widget_v1"
        private const val KEY_LAST_REPLY = "last_reply"

        fun getLastReplySnippet(context: Context): String =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LAST_REPLY, "轻触这里向胖嘟提问或发起任务…").orEmpty()

        fun notifyLatestReply(context: Context, replyText: String) {
            val app = context.applicationContext
            val snippet = replyText.trim().replace('\n', ' ').take(80).ifBlank { "轻触这里向胖嘟提问…" }
            app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_LAST_REPLY, snippet).apply()
            runCatching {
                val mgr = AppWidgetManager.getInstance(app)
                val ids = mgr.getAppWidgetIds(ComponentName(app, PangduAppWidgetProvider::class.java))
                for (id in ids) {
                    updateSingleWidget(app, mgr, id, snippet)
                }
            }
        }

        private fun updateSingleWidget(context: Context, manager: AppWidgetManager, widgetId: Int, snippet: String) {
            val views = RemoteViews(context.packageName, R.layout.pangdu_app_widget)
            val charName = PetPreferences.characterName(PetPreferences(context).characterId)
            views.setTextViewText(R.id.widget_title, "问 $charName")
            views.setTextViewText(R.id.widget_reply_preview, snippet)

            val chatIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingChat = PendingIntent.getActivity(
                context, 901, chatIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, pendingChat)
            manager.updateAppWidget(widgetId, views)
        }
    }
}

/**
 * T70-04: Quick Settings Tile for one-tap voice interaction ("一键开始语音").
 */
class PangduVoiceTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            label = "胖嘟语音"
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val intent = PetController.chatIntent(this, voice = true)
        val pending = PendingIntent.getActivity(
            this, 902, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(pending)
        } else {
            // Android 12 and 13 expose only the Intent overload.
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }
}
