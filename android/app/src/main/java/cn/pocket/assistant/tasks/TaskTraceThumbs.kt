package cn.pocket.assistant.tasks

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.File
import java.security.MessageDigest

object TaskTraceThumbs {
    private const val MAX_SOURCE_BYTES = 4 * 1024 * 1024
    private const val SHORT_SIDE = 240

    fun save(context: Context, taskId: String, stepId: String, dataUrl: String?): String? {
        val encoded = dataUrl?.substringAfter(',', missingDelimiterValue = "")?.takeIf(String::isNotBlank) ?: return null
        val bytes = runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull()
            ?.takeIf { it.size in 1..MAX_SOURCE_BYTES } ?: return null
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val shortSide = minOf(bitmap.width, bitmap.height)
        val scaled = if (shortSide > SHORT_SIDE) {
            val ratio = SHORT_SIDE.toFloat() / shortSide
            Bitmap.createScaledBitmap(bitmap, (bitmap.width * ratio).toInt(), (bitmap.height * ratio).toInt(), true)
        } else bitmap
        return try {
            val directory = File(context.filesDir, "trace-thumbs").apply { mkdirs() }
            val name = "${safeId(taskId)}-${safeId(stepId)}.jpg"
            val destination = File(directory, name)
            destination.outputStream().use { output -> check(scaled.compress(Bitmap.CompressFormat.JPEG, 78, output)) }
            name
        } catch (_: Exception) {
            null
        } finally {
            if (scaled !== bitmap) scaled.recycle()
            bitmap.recycle()
        }
    }

    private fun safeId(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).take(12).joinToString("") { "%02x".format(it) }
}
