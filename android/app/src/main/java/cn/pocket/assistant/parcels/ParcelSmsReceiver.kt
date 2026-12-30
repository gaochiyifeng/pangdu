package cn.pocket.assistant.parcels

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Telephony
import cn.pocket.assistant.privacy.PrivacyCenter
import cn.pocket.assistant.privacy.PrivacyLedger

internal object ParcelSmsAccess {
    private fun settings(context: Context) = context.getSharedPreferences("parcel-sms", Context.MODE_PRIVATE)
    fun enabled(context: Context) = settings(context).getBoolean("incoming", false) &&
        context.checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
    fun set(context: Context, allow: Boolean) {
        settings(context).edit().putBoolean("incoming", allow).apply()
    }
}

/** Read only authorized incoming messages. Never persist the message body or sender. */
class ParcelSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION ||
            !ParcelSmsAccess.enabled(context)) return
        val parts = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }.getOrNull() ?: return
        if (parts.isEmpty() || parts.any { it == null || it.messageBody == null } ||
            parts.any { it.originatingAddress != parts.first().originatingAddress }) return
        val text = parts.joinToString("") { it.messageBody.orEmpty() }
        if (ParcelExtractor.extract(text) == null) return
        PrivacyCenter.get(context).record("短信", PrivacyLedger.PARCEL_READ, PrivacyLedger.PARCEL_PURPOSE)
        runCatching { ParcelCollector.get(context).ingest(listOf(text), parts.minOf { it.timestampMillis }) }
    }
}
