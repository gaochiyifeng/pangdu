package cn.pocket.assistant.pc

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/** The computer cannot supply an output URI, name or extension. No broad storage permission. */
internal object HostedReportDownload {
    data class Saved(val uri: Uri, val name: String)
    fun save(resolver: ContentResolver, report: HostedReport, data: ByteArray): Saved {
        require(report.matches(data))
        val date = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        val name = "Pangdu-" + date + "-" + UUID.randomUUID().toString().take(8) + ".md"
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val row = ContentValues().apply {
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/胖嘟")
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/markdown")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(collection, row))
        try {
            checkNotNull(resolver.openOutputStream(uri, "w")).use { it.write(data) }
            checkNotNull(resolver.openInputStream(uri)).use {
                val copy = ByteArray(data.size)
                var position = 0
                while (position < copy.size) {
                    val length = it.read(copy, position, copy.size - position)
                    check(length > 0)
                    position += length
                }
                check(it.read() == -1 && report.matches(copy))
            }
            val actual = resolver.query(uri,arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),null,null,null)?.use {
                check(it.moveToFirst())
                it.getString(0)
            } ?: error("未读到报告名")
            check(actual.endsWith(".md", ignoreCase=true))
            val publish = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            check(resolver.update(uri, publish, null, null) == 1)
            return Saved(uri, actual)
        } catch (e: Exception) {
            // This call created the pending row. No previously published file is touched.
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }
}
