package cn.pocket.assistant.ledger

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * T09-04: books payments from WeChat/Alipay notifications, only after the user grants notification
 * access. Non-payment notifications are ignored before any parsing happens.
 */
class LedgerNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val packageName = sbn?.packageName ?: return
        if (LedgerParser.sourceOf(packageName) == null) return
        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence("android.title")?.toString().orEmpty()
        val text = extras.getCharSequence("android.text")?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        val booked = LedgerCollector.get(this).ingest(packageName, title, text)
        if (booked) {
            // T09-08: audited locally; the raw text is never stored in the privacy entry.
            cn.pocket.assistant.privacy.PrivacyCenter.get(this)
                .record(cn.pocket.assistant.privacy.PrivacyCenter.appLabel(packageName), "支付通知：$title", "自动记账")
        }
    }
}
