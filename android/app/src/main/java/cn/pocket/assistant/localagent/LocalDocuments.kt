package cn.pocket.assistant.localagent

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Access is limited to a user-selected local SAF tree. No paths, grants or document data are persisted. */
internal class LocalDocuments(private val resolver: ContentResolver, private val root: Uri) {
    private val rootId = DocumentsContract.getTreeDocumentId(root)
    private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)

    init {
        require(root.scheme == "content" && root.authority == "com.android.externalstorage.documents" &&
            DocumentsContract.isTreeUri(root) && selectedRootAllowed(rootId)) { "请选择本机存储下的一个普通文件夹。" }
    }

    val label: String get() = rootId.substringAfter(':')

    suspend fun scan(cancel: CancellationSignal): LocalReview {
        val rows = mutableListOf<LocalEntry>()
        val queue = ArrayDeque<Pair<String, Int>>()
        queue.addLast(rootId to 0)
        var partial = false
        var visited = 0
        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            cancel.throwIfCanceled()
            val (parent, depth) = queue.removeFirst()
            val uri = DocumentsContract.buildChildDocumentsUriUsingTree(root, parent)
            val cursor = resolver.query(uri, columns, null, null, null, cancel)
            if (cursor == null) {
                if (depth == 0) throw IOException()
                partial = true
                continue
            }
            cursor.use {
                while (it.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    cancel.throwIfCanceled()
                    if (++visited > 2500) return LocalReview(rows, true)
                    val id = it.getString(0).orEmpty()
                    val name = it.getString(1).orEmpty()
                    if (!permittedChild(parent, id, name)) { partial = true; continue }
                    val folder = it.getString(2) == Document.MIME_TYPE_DIR
                    val size = if (folder || it.isNull(3)) null else it.getLong(3).takeIf { count -> count >= 0 }
                    rows.add(LocalEntry(id, id.removePrefix("$rootId/"), folder, size))
                    if (folder) {
                        if (depth < 5 && !name.startsWith('.')) queue.addLast(id to depth + 1)
                        else partial = true
                    }
                }
            }
        }
        return LocalReview(rows, partial)
    }

    suspend fun summary(entry: LocalEntry, cancel: CancellationSignal): String {
        require(!entry.directory && isLocalDocument(entry.path) && entry.id == "$rootId/${entry.path}" &&
            selectedRootAllowed(entry.id)) { "请在本次选择的目录内重新选择文档。" }
        require((entry.bytes ?: 0) <= MAX_TEXT_BYTES) { "文档超过 128 KiB，请选择更小的文件。" }
        val uri = DocumentsContract.buildDocumentUriUsingTree(root, entry.id)
        val handle = resolver.openAssetFileDescriptor(uri, "r", cancel) ?: throw IOException()
        val bytes = ByteArrayOutputStream()
        handle.use { descriptor ->
            descriptor.createInputStream().use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    cancel.throwIfCanceled()
                    val length = input.read(buffer)
                    if (length < 0) break
                    require(length > 0 && bytes.size() + length <= MAX_TEXT_BYTES) { "文件过大或无法读取。" }
                    bytes.write(buffer, 0, length)
                }
            }
        }
        currentCoroutineContext().ensureActive()
        return summarizeDocument(bytes.toByteArray())
    }
}
