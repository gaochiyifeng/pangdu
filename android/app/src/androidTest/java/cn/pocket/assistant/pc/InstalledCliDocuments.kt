package cn.pocket.assistant.pc

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.BaseColumns
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.BuildConfig
import java.io.DataInputStream

/** Local storage and real system picker for the isolated CLI UI test. No shell or storage grants. */
internal class InstalledCliDocuments(val context: Context) {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    init {
        check(BuildConfig.DEBUG && Build.MODEL.contains("sdk", ignoreCase = true) &&
            InstrumentationRegistry.getArguments().getString("cli_ui") == "yes")
        check(context.packageName == instrumentation.targetContext.packageName)
    }

    private val resolver = context.contentResolver
    private val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val folder = Environment.DIRECTORY_DOWNLOADS + "/"
    private val filename = "qa-log.txt"
    private val source = "PANGDU LOG\nOK 2\nERROR 1\n".toByteArray(Charsets.UTF_8)
    private val reportName = Regex("""Pangdu-\d{8}-\d{6}-[0-9a-f]{8}\.md""")
    private val pickerPackages = setOf("com.android.documentsui", "com.google.android.documentsui")
    private val downloadLabels = setOf("Downloads", "下载内容", "下载")
    private val rootsLabels = setOf("Show roots", "Open navigation drawer", "显示根目录", "打开导航抽屉")

    private data class Row(val uri: Uri, val name: String, val path: String, val owner: String?,
                           val generation: Long, val bytes: Long, val pending: Boolean)

    private var input: Uri? = null
    private var before = emptySet<Uri>()
    private val confirmed = mutableMapOf<Row, HostedReport>()

    private fun rows(pattern: String): List<Row> {
        val fields = arrayOf(BaseColumns._ID, MediaColumns.DISPLAY_NAME, MediaColumns.RELATIVE_PATH,
            MediaColumns.OWNER_PACKAGE_NAME, MediaColumns.GENERATION_ADDED, MediaColumns.SIZE, MediaColumns.IS_PENDING)
        return checkNotNull(resolver.query(downloads, fields, "${MediaColumns.DISPLAY_NAME} LIKE ?",
            arrayOf(pattern), null)).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(Row(ContentUris.withAppendedId(downloads, cursor.getLong(0)), cursor.getString(1),
                        cursor.getString(2).orEmpty(), cursor.getString(3), cursor.getLong(4), cursor.getLong(5),
                        cursor.getInt(6) != 0))
                }
            }
        }
    }

    private fun read(row: Row, expected: Int): ByteArray {
        check(row.owner == context.packageName && !row.pending && row.bytes == expected.toLong())
        return DataInputStream(checkNotNull(resolver.openInputStream(row.uri))).use { stream ->
            ByteArray(expected).also {
                stream.readFully(it)
                check(stream.read() == -1)
            }
        }
    }

    private fun verifyInput() {
        val row = checkNotNull(rows(filename).singleOrNull()) { "Expected one unambiguous fixture download" }
        check(row.uri == input && row.name == filename && row.path == folder)
        check(read(row, source.size).contentEquals(source))
    }

    fun seed() {
        check(input == null && rows(filename).isEmpty()) { "Refusing an existing qa-log.txt" }
        before = rows("Pangdu-%.md").map { it.uri }.toSet()
        val uri = checkNotNull(resolver.insert(downloads, ContentValues().apply {
            put(MediaColumns.DISPLAY_NAME, filename)
            put(MediaColumns.RELATIVE_PATH, folder)
            put(MediaColumns.MIME_TYPE, "text/plain")
            put(MediaColumns.IS_PENDING, 1)
        }))
        input = uri
        try {
            checkNotNull(resolver.openOutputStream(uri, "w")).use { it.write(source) }
            val publish = ContentValues().apply { put(MediaColumns.IS_PENDING, 0) }
            check(resolver.update(uri, publish, null, null) == 1)
            // A collision can make MediaStore assign a suffix even if the prior row was invisible.
            verifyInput()
        } catch (error: Throwable) {
            cleanup()
            throw error
        }
    }

    private fun visible(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> = buildList {
        fun visit(node: AccessibilityNodeInfo) {
            if (node.isVisibleToUser && node.packageName?.toString() == root.packageName?.toString()) add(node)
            for (index in 0 until node.childCount) node.getChild(index)?.let(::visit)
        }
        visit(root)
    }

    private fun click(node: AccessibilityNodeInfo) {
        val target = generateSequence(node) { it.parent }.takeWhile {
            it.packageName?.toString().orEmpty() in pickerPackages && it.windowId == node.windowId
        }.firstOrNull { item ->
            item.isVisibleToUser && item.isEnabled && (item.isClickable ||
                item.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
        }
        check(target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            "DocumentsUI item has no actionable row"
        }
    }

    fun pick() {
        verifyInput()
        val automation = instrumentation.uiAutomation
        val started = SystemClock.elapsedRealtime()
        var openedRoots = false
        var choseDownloads = false
        while (SystemClock.elapsedRealtime() - started < 20_000) {
            val root = automation.rootInActiveWindow
            if (root != null && root.packageName?.toString().orEmpty() in pickerPackages) {
                val nodes = visible(root)
                val matches = nodes.filter { it.text?.toString() == filename }.ifEmpty {
                    nodes.filter { it.contentDescription?.toString() == filename }
                }
                check(matches.size <= 1) { "Ambiguous qa-log.txt in DocumentsUI" }
                if (matches.size == 1) {
                    verifyInput()
                    click(matches.single())
                    return
                }
                // Prefer the recent file. If absent, use the picker drawer's local Downloads entry.
                if (!choseDownloads && SystemClock.elapsedRealtime() - started > 1_500) {
                    val roots = nodes.singleOrNull { it.contentDescription?.toString().orEmpty() in rootsLabels }
                    val local = nodes.filter { it.text?.toString().orEmpty() in downloadLabels }
                    if (local.size == 1 && (openedRoots || roots == null)) {
                        click(local.single())
                        choseDownloads = true
                    } else if (!openedRoots && roots != null) {
                        click(roots)
                        openedRoots = true
                    }
                }
            }
            SystemClock.sleep(150)
        }
        error("System DocumentsUI did not show a unique qa-log.txt")
    }

    fun assertSaved(report: HostedReport) {
        check(input != null)
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val candidates = rows("Pangdu-%.md").filter {
                it.owner == context.packageName && it.path == folder + "胖嘟/" && reportName.matches(it.name) &&
                    !it.pending && it.uri !in before && it !in confirmed && it.bytes == report.bytes.toLong()
            }
            val matching = candidates.filter { report.matches(read(it, report.bytes)) }
            check(matching.size <= 1) { "Multiple matching new report downloads" }
            if (matching.size == 1) {
                confirmed[matching.single()] = report
                return
            }
            SystemClock.sleep(150)
        }
        error("No newly published report matched the expected size and SHA-256")
    }

    fun cleanup() {
        try {
            for ((row, report) in confirmed) {
                if (row in rows(row.name) && report.matches(read(row, report.bytes))) {
                    check(resolver.delete(row.uri, null, null) == 1)
                }
            }
            confirmed.clear()
        } finally {
            input?.let { uri ->
                resolver.delete(uri, null, null)
                input = null
            }
        }
    }
}
