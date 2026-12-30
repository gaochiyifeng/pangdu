package cn.pocket.assistant.attachments

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import cn.pocket.assistant.core.Turn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import cn.pocket.assistant.storage.readNBytesCompat
import java.io.File
import cn.pocket.assistant.storage.readNBytesCompat
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.UUID

/** SAF grants are used only while importing. Copies live in this app's private storage. */
class AttachmentStore(context: Context) {
    private val app = context.applicationContext
    private val root = File(app.filesDir, "chat-attachments")

    suspend fun importFile(uri: Uri): AttachmentRef = withContext(Dispatchers.IO) {
        require(uri.scheme == "content") { "请使用系统文件选择器添加附件。" }
        val resolver = app.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }.orEmpty().replace(Regex("[\\p{Cntrl}/\\\\]"), "_").take(160).ifBlank { "附件" }
        val declaredMime = resolver.getType(uri)?.lowercase()?.substringBefore(';')
        val extension = name.substringAfterLast('.', "").lowercase()
        val textCandidate = extension in AttachmentLimits.TEXT_EXTENSIONS
        val docCandidate = extension in setOf("pdf", "docx") || declaredMime in setOf("application/pdf", "application/vnd.openxmlformats-officedocument.wordprocessingml.document")
        val imageCandidate = declaredMime in setOf("image/png", "image/jpeg", "image/webp") || extension in setOf("png", "jpg", "jpeg", "webp")
        require(textCandidate || docCandidate || imageCandidate) { "当前支持 JPEG / PNG / WebP 图片、PDF / Word(.docx) 文档和 UTF-8 TXT / MD / CSV / JSON 等文本。" }
        val limit = if (textCandidate && !imageCandidate && !docCandidate) AttachmentLimits.MAX_TEXT_BYTES else AttachmentLimits.MAX_ORIGINAL_IMAGE_BYTES
        val bytes = resolver.openInputStream(uri)?.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                require(output.size().toLong() + n <= limit) { if (limit == AttachmentLimits.MAX_TEXT_BYTES) "文本附件不能超过 128 KB。" else "原始文件不能超过 16 MB。" }
                output.write(buffer, 0, n)
            }
            output.toByteArray()
        } ?: error("无法读取所选附件，请重新选择。")
        ensureActive()
        val actualImageMime = AttachmentLimits.imageMime(bytes)
        val id = UUID.randomUUID().toString()
        val payload: ByteArray
        val ref: AttachmentRef
        if (actualImageMime != null) {
            require(imageCandidate) { "文件内容是图片，请使用正确的图片扩展名。" }
            require(declaredMime == null || declaredMime !in setOf("image/png", "image/jpeg", "image/webp") || declaredMime == actualImageMime) { "图片的实际格式与文件声明不一致，请重新导出后添加。" }
            var bitmap: Bitmap? = null
            try {
                bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                    val width = info.size.width
                    val height = info.size.height
                    require(width > 0 && height > 0 && width.toLong() * height <= 100_000_000L) { "图片尺寸过大或无效，请先缩小图片。" }
                    val ratio = minOf(1.0, AttachmentLimits.MAX_IMAGE_SIDE.toDouble() / maxOf(width, height))
                    decoder.setTargetSize(maxOf(1, (width * ratio).toInt()), maxOf(1, (height * ratio).toInt()))
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
                val output = ByteArrayOutputStream()
                check(bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 85, output)) { "图片转换失败，请换一张图片。" }
                var converted = output.toByteArray()
                if (converted.size > AttachmentLimits.MAX_IMAGE_BYTES) {
                    output.reset()
                    check(bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 65, output)) { "图片转换失败。" }
                    converted = output.toByteArray()
                }
                require(converted.size <= AttachmentLimits.MAX_IMAGE_BYTES) { "压缩后的图片仍超过 2 MB，请先缩小图片。" }
                payload = converted
                ref = AttachmentRef(id, name, "image/webp", AttachmentKind.IMAGE, payload.size, AttachmentLimits.sha256(payload), bitmap.width, bitmap.height).requireValid()
            } catch (e: CancellationException) { throw e }
            catch (e: IllegalArgumentException) { throw e }
            catch (_: Exception) { throw IllegalArgumentException("图片无法解码，请选择完整的 JPEG、PNG 或 WebP 文件。") }
            finally { bitmap?.recycle() }
        } else if (docCandidate) {
            // T70-05: Extract plain text from PDF or Word (.docx), capped to fit text attachment budget
            val isPdf = extension == "pdf" || declaredMime == "application/pdf" || (bytes.size >= 5 && String(bytes, 0, 5, Charsets.US_ASCII) == "%PDF-")
            val extractedText = if (isPdf) {
                DocumentTextExtractor.extractPdfText(app, bytes)
            } else {
                DocumentTextExtractor.extractDocxText(bytes)
            }
            var utf8 = extractedText.toByteArray(Charsets.UTF_8)
            if (utf8.size > AttachmentLimits.MAX_TEXT_BYTES) {
                utf8 = extractedText.take(36_000).toByteArray(Charsets.UTF_8)
            }
            AttachmentLimits.decodeText(utf8)
            payload = utf8
            ref = AttachmentRef(id, name, "text/plain", AttachmentKind.TEXT, payload.size, AttachmentLimits.sha256(payload)).requireValid()
        } else {
            require(textCandidate && !imageCandidate) { "文件不是有效的 JPEG、PNG 或 WebP 图片。" }
            AttachmentLimits.decodeText(bytes)
            payload = bytes
            ref = AttachmentRef(id, name, "text/plain", AttachmentKind.TEXT, payload.size, AttachmentLimits.sha256(payload)).requireValid()
        }
        ensureActive()
        check(root.isDirectory || root.mkdirs()) { "无法创建附件存储目录。" }
        val temporary = File(root, "$id.tmp")
        try {
            FileOutputStream(temporary).use { out -> out.write(payload); out.fd.sync() }
            ensureActive()
            check(temporary.renameTo(file(ref))) { "无法保存附件，请检查剩余存储空间。" }
        } finally { temporary.delete() }
        ref
    }

    /** Atomic batch: the limit is checked before opening any selected file, no silent truncation. */
    suspend fun importAll(uris: List<Uri>, existing: List<AttachmentRef> = emptyList()): List<AttachmentRef> {
        AttachmentLimits.requireSelection(existing, uris.size)
        val added = mutableListOf<AttachmentRef>()
        try {
            for (uri in uris) added += importFile(uri)
            return added
        } catch (e: Exception) {
            added.forEach { delete(it) }
            throw e
        }
    }

    /** Hydrate before ContextCompactor. The original turns and temporary screenshots are untouched. */
    suspend fun hydrate(turns: List<Turn>): List<Turn> = withContext(Dispatchers.IO) {
        AttachmentPayloads.hydrate(turns) { ref ->
            ensureActive()
            readVerified(ref)
        }
    }

    suspend fun text(ref: AttachmentRef): String = withContext(Dispatchers.IO) {
        require(ref.kind == AttachmentKind.TEXT)
        AttachmentLimits.decodeText(readVerified(ref))
    }

    /** Preview uses only already imported private copies, never arbitrary external paths. */
    suspend fun thumbnail(ref: AttachmentRef): Bitmap? = withContext(Dispatchers.IO) {
        if (ref.kind != AttachmentKind.IMAGE) return@withContext null
        val bytes = readVerified(ref)
        val options = BitmapFactory.Options().apply { inSampleSize = maxOf(1, maxOf(ref.width, ref.height) / 160) }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    fun delete(ref: AttachmentRef) { file(ref).delete() }

    /** Call only after a successful state load/save, with every live history and draft reference. */
    suspend fun prune(keepIds: Set<String>): Int = withContext(Dispatchers.IO) {
        val ownedName = Regex("([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\\.(blob|tmp)")
        var removed = 0
        root.listFiles().orEmpty().forEach { candidate ->
            ensureActive()
            val id = ownedName.matchEntire(candidate.name)?.groupValues?.get(1)
            // Never recurse or touch unrelated names/directories in private storage.
            if (id != null && id !in keepIds && candidate.isFile && candidate.delete()) removed++
        }
        removed
    }

    private fun file(ref: AttachmentRef): File = File(root, ref.requireValid().id + ".blob")

    private fun readVerified(ref: AttachmentRef): ByteArray {
        val source = file(ref)
        require(source.isFile && source.length() == ref.sizeBytes.toLong()) { "附件“${ref.name}”已丢失或损坏，已停止发送；请重新添加。" }
        val bytes = source.inputStream().use { it.readNBytesCompat(ref.sizeBytes + 1) }
        require(bytes.size == ref.sizeBytes && AttachmentLimits.sha256(bytes) == ref.sha256) { "附件“${ref.name}”校验失败，已停止发送；请重新添加。" }
        if (ref.kind == AttachmentKind.IMAGE) require(AttachmentLimits.imageMime(bytes) == ref.mimeType) { "图片附件格式校验失败。" }
        return bytes
    }
}
