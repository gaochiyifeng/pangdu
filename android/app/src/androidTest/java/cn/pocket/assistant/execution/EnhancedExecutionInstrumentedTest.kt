package cn.pocket.assistant.execution

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.storage.ScopedFiles
import cn.pocket.assistant.storage.StorageAccess
import cn.pocket.assistant.storage.SecureScopedFiles
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class EnhancedExecutionInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext
    @Test fun ordinaryShellHasRealExitAndCancellationIsIsolated() {
        val directory = File(app.cacheDir, "execution-test").apply { mkdirs() }
        ProcessJobs().use { jobs ->
            val first = jobs.start("sleep 20 & echo CHILD=\$!; wait", directory, 30_000).getString("task_id")
            val second = jobs.start("echo independent; echo diagnostic >&2; exit 7", directory, 10_000).getString("task_id")
            await { jobs.status(first).optString("stdout").contains("CHILD=") }
            val childPid = jobs.status(first).getString("stdout").substringAfter("CHILD=").trim().toInt()
            jobs.cancel(first)
            await { !jobs.status(first).getBoolean("running") && !jobs.status(second).getBoolean("running") }
            val done = jobs.status(second)
            assertEquals(7, done.getInt("exit_code")); assertTrue(done.getString("stdout").contains("independent")); assertTrue(done.getString("stderr").contains("diagnostic"))
            await { val stat = File("/proc/$childPid/stat"); !stat.exists() || runCatching { stat.readText().substringAfterLast(") ").startsWith("Z ") }.getOrDefault(true) }
            assertTrue(jobs.status(first).getBoolean("cancelled"))
        }
    }
    @Test fun workspaceReadWriteRequiresDistinctDeleteGrant() {
        val storage = StorageAccess(app)
        val path = "instrumented-${System.nanoTime()}.txt"
        val written = storage.execute(JSONObject().put("action", "write").put("path", path).put("text", "真实文件测试"))
        assertEquals("真实文件测试", storage.execute(JSONObject().put("action", "read").put("path", path)).getString("text"))
        val old = storage.deleteAllowed("workspace")
        try {
            storage.allowDelete("workspace", false)
            val request = JSONObject().put("action", "delete").put("path", path).put("expected_sha256", written.getString("sha256"))
            assertTrue(runCatching { storage.execute(request) }.isFailure)
            storage.allowDelete("workspace", true)
            assertTrue(storage.execute(request).getBoolean("deleted"))
        } finally { storage.allowDelete("workspace", old); File(storage.workspace, path).delete() }
    }
    @Test fun installedApkStartsRealShellBinderAndScopedFiles() {
        val nonce = ExecutionHandoffHub.prepare(app)
        val apk = app.applicationInfo.sourceDir
        val directory = "/data/local/tmp/pangdu-execution-test-${app.applicationInfo.uid}"
        val log = "$directory/start.log"
        val command = "mkdir -p ${quote(directory)}; CLASSPATH=${quote(apk)} /system/bin/app_process /system/bin cn.pocket.assistant.execution.ExecutionAdbMain " +
            listOf(app.packageName, app.applicationInfo.uid.toString(), nonce, ScopedFiles.hash(File(apk))).joinToString(" ") { quote(it) } + " >${quote(log)} 2>&1 </dev/null &"
        shell(command)
        try {
            try { await(15_000) { ExecutionHandoffHub.endpoint != null } }
            catch (e: AssertionError) { throw AssertionError("真实ADB helper未完成握手：" + shell("cat ${quote(log)}"), e) }
            val binder = requireNotNull(ExecutionHandoffHub.endpoint)
            assertEquals(2000, ExecutionBinder.call(binder, JSONObject().put("operation", "identity")).getInt("uid"))
            val scope = ExecutionBinder.call(binder, JSONObject().put("operation", "file_scope").put("scope_root", directory))
            val rootKey = scope.getString("file_key")
            val made = ExecutionBinder.call(binder, JSONObject().put("operation", "file").put("scope_root", directory).put("expected_root_key", rootKey).put("request", JSONObject().put("action", "mkdir").put("path", "nested")))
            assertTrue(made.getBoolean("created"))
            val written = ExecutionBinder.call(binder, JSONObject().put("operation", "file").put("scope_root", directory).put("expected_root_key", rootKey).put("request", JSONObject().put("action", "write").put("path", "nested/sample.txt").put("text", "shell backend verified")))
            val read = ExecutionBinder.call(binder, JSONObject().put("operation", "file").put("scope_root", directory).put("expected_root_key", rootKey).put("request", JSONObject().put("action", "read").put("path", "nested/sample.txt")))
            assertEquals("shell backend verified", read.getString("text")); assertEquals(written.getString("sha256"), read.getString("sha256"))
        } finally { ExecutionHandoffHub.detach(); shell("rm -rf ${quote(directory)}") }
    }
    @Test fun secureDirectoryHandlesRejectFinalAndAncestorSymlinks() {
        val base = File(app.cacheDir, "secure-scope-${System.nanoTime()}").apply { mkdirs() }
        val outside = File(app.cacheDir, "secure-outside-${System.nanoTime()}").apply { mkdirs() }
        try {
            File(outside, "secret.txt").writeText("must stay unchanged")
            java.nio.file.Files.createSymbolicLink(File(base, "escape").toPath(), outside.toPath())
            java.nio.file.Files.createSymbolicLink(File(base, "linked.txt").toPath(), File(outside, "secret.txt").toPath())
            val expected = ScopedFiles.hash(File(outside, "secret.txt"))
            listOf("escape/secret.txt", "linked.txt").forEach { path ->
                assertTrue(runCatching { SecureScopedFiles.execute(base, JSONObject().put("action", "read").put("path", path)) }.isFailure)
                assertTrue(runCatching { SecureScopedFiles.execute(base, JSONObject().put("action", "write").put("path", path).put("text", "wrong").put("expected_sha256", expected)) }.isFailure)
            }
            assertEquals("must stay unchanged", File(outside, "secret.txt").readText())
            val written = SecureScopedFiles.execute(base, JSONObject().put("action", "write").put("path", "own.txt").put("text", "before"))
            val updated = SecureScopedFiles.execute(base, JSONObject().put("action", "write").put("path", "own.txt").put("text", "after").put("expected_sha256", written.getString("sha256")))
            assertEquals("after", File(base, "own.txt").readText())
            assertFalse(updated.getBoolean("atomic")); assertTrue(updated.has("backup_name"))
        } finally {
            java.nio.file.Files.deleteIfExists(File(base, "escape").toPath())
            java.nio.file.Files.deleteIfExists(File(base, "linked.txt").toPath())
            base.deleteRecursively(); outside.deleteRecursively()
        }
    }
    @Test fun replacedScopeRootRequiresNewAuthorization() {
        val base = File(app.cacheDir, "pinned-scope-${System.nanoTime()}").apply { mkdirs() }
        val moved = File(app.cacheDir, "pinned-original-${System.nanoTime()}")
        try {
            val identity = SecureScopedFiles.identity(base)
            assertTrue(base.renameTo(moved)); assertTrue(base.mkdir())
            File(base, "other.txt").writeText("replacement")
            assertTrue(runCatching { SecureScopedFiles.execute(base, JSONObject().put("action", "read").put("path", "other.txt"), identity.getString("file_key")) }.isFailure)
        } finally { base.deleteRecursively(); moved.deleteRecursively() }
    }
    @Test fun secureMkdirBackupModeAndRestoreReportActualMetadata() {
        val base = File(app.cacheDir, "secure-restore-${System.nanoTime()}").apply { mkdirs() }.canonicalFile
        try {
            val key = SecureScopedFiles.identity(base).getString("file_key")
            SecureScopedFiles.execute(base, JSONObject().put("action", "mkdir").put("path", "documents"), key)
            val path = "documents/state.txt"
            val written = SecureScopedFiles.execute(base, JSONObject().put("action", "write").put("path", path).put("text", "before"), key)
            val originalKey = java.nio.file.Files.readAttributes(File(base, path).toPath(), java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()
            val updated = SecureScopedFiles.execute(base, JSONObject().put("action", "write").put("path", path).put("text", "after").put("expected_sha256", written.getString("sha256")), key)
            val permissions = java.nio.file.Files.getPosixFilePermissions(File(base, "documents/${updated.getString("backup_name")}").toPath())
            assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"), permissions)
            val trash = SecureScopedFiles.execute(base, JSONObject().put("action", "trash").put("path", path).put("expected_sha256", updated.getString("sha256")), key)
            val restored = SecureScopedFiles.execute(base, JSONObject().put("action", "restore").put("trash_id", trash.getString("trash_id")), key)
            assertEquals("after", File(base, path).readText())
            val originalBackup = File(base, ".pangdu-trash-${trash.getString("trash_id")}.data")
            val originalMetadata = File(base, ".pangdu-trash-${trash.getString("trash_id")}.json")
            if (restored.getBoolean("metadata_preserved")) {
                assertEquals(originalKey, java.nio.file.Files.readAttributes(File(base, path).toPath(), java.nio.file.attribute.BasicFileAttributes::class.java).fileKey())
                assertFalse(originalBackup.exists()); assertFalse(originalMetadata.exists())
            } else {
                assertTrue(restored.getBoolean("original_backup_retained"))
                assertTrue(originalBackup.isFile); assertTrue(originalMetadata.isFile)
                assertEquals("after", originalBackup.readText())
                assertEquals(originalKey, java.nio.file.Files.readAttributes(originalBackup.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java).fileKey())
                assertNotEquals(originalKey, java.nio.file.Files.readAttributes(File(base, path).toPath(), java.nio.file.attribute.BasicFileAttributes::class.java).fileKey())
            }
        } finally { base.deleteRecursively() }
    }
    private fun shell(command: String): String {
        // UiAutomation executes argv directly. Feed a script to sh rather than relying on Runtime.exec parsing ';' or quotes.
        val pipes = instrumentation.uiAutomation.executeShellCommandRw("/system/bin/sh")
        android.os.ParcelFileDescriptor.AutoCloseOutputStream(pipes[1]).use { it.write((command + "\n").toByteArray(Charsets.UTF_8)) }
        return android.os.ParcelFileDescriptor.AutoCloseInputStream(pipes[0]).bufferedReader().use { it.readText() }
    }
    private fun await(timeout: Long = 7000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeout
        while (!condition() && System.currentTimeMillis() < end) Thread.sleep(50)
        assertTrue("等待执行结果超时", condition())
    }
    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
}
