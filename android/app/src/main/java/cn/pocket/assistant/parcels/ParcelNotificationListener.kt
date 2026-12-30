package cn.pocket.assistant.parcels

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import cn.pocket.assistant.privacy.PrivacyCenter
import cn.pocket.assistant.privacy.PrivacyLedger

/** Only the parsed fields are kept. The audit records access without copying the notification. */
class ParcelNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        if (sbn.packageName == packageName || notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val extras = notification.extras ?: return
        val combined = ParcelExtractor.notificationText(
            extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty(),
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        )
        if (ParcelExtractor.extract(combined) == null) return
        PrivacyCenter.get(this).record(
            PrivacyCenter.appLabel(sbn.packageName), PrivacyLedger.PARCEL_READ, PrivacyLedger.PARCEL_PURPOSE
        )
        // A failed write must not terminate the listener or log the notification.
        runCatching { ParcelCollector.get(this).ingest(listOf(combined), sbn.postTime) }
    }
}
