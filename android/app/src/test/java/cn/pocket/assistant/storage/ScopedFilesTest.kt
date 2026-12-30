package cn.pocket.assistant.storage

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class ScopedFilesTest {
    @Test fun traversalAndAbsolutePathsAreRejected() {
        val root = Files.createTempDirectory("pangdu-scope").toFile()
        try {
            listOf("../secret", "/etc/passwd", "one/../../secret").forEach { path ->
                assertTrue(runCatching { ScopedFiles.resolve(root, path) }.isFailure)
            }
        } finally { root.deleteRecursively() }
    }
    @Test fun staleWriteDoesNotOverwriteAndTrashRestoresExactBytes() {
        val root = Files.createTempDirectory("pangdu-files").toFile()
        try {
            val write = ScopedFiles.execute(root, JSONObject().put("action", "write").put("path", "测试文档.txt").put("text", "hello 世界"))
            val digest = write.getString("sha256")
            assertTrue(runCatching { ScopedFiles.execute(root, JSONObject().put("action", "write").put("path", "测试文档.txt").put("text", "wrong").put("expected_sha256", "0".repeat(64))) }.isFailure)
            val read = ScopedFiles.execute(root, JSONObject().put("action", "read").put("path", "测试文档.txt"))
            assertEquals("hello 世界", read.getString("text"))
            val trash = ScopedFiles.execute(root, JSONObject().put("action", "trash").put("path", "测试文档.txt").put("expected_sha256", digest))
            assertEquals(0, trash.getInt("released_bytes"))
            assertFalse(root.resolve("测试文档.txt").exists())
            ScopedFiles.execute(root, JSONObject().put("action", "restore").put("trash_id", trash.getString("trash_id")))
            assertEquals(digest, ScopedFiles.hash(root.resolve("测试文档.txt")))
        } finally { root.deleteRecursively() }
    }
    @Test fun copyMoveAndAppendRetainVerifiedContent() {
        val root = Files.createTempDirectory("pangdu-copy").toFile()
        try {
            root.resolve("a.txt").writeText("a")
            val digest = ScopedFiles.hash(root.resolve("a.txt"))
            ScopedFiles.execute(root, JSONObject().put("action", "copy").put("path", "a.txt").put("destination", "b.txt").put("expected_sha256", digest))
            ScopedFiles.execute(root, JSONObject().put("action", "move").put("path", "b.txt").put("destination", "c.txt").put("expected_sha256", digest))
            ScopedFiles.execute(root, JSONObject().put("action", "append").put("path", "c.txt").put("text", "b").put("expected_sha256", digest))
            assertEquals("ab", root.resolve("c.txt").readText())
            assertTrue(root.resolve("a.txt").exists()); assertFalse(root.resolve("b.txt").exists())
        } finally { root.deleteRecursively() }
    }
    @Test fun scanReturnsEvidenceWithoutDeleting() {
        val root = Files.createTempDirectory("pangdu-scan").toFile()
        try {
            root.resolve("first.txt").writeText("equal"); root.resolve("second.txt").writeText("equal")
            root.resolve("bad.zip").writeText("not a zip")
            val scan = ScopedFiles.execute(root, JSONObject().put("action", "scan"))
            assertEquals(1, scan.getJSONArray("duplicates").length())
            assertEquals(1, scan.getJSONArray("format_checks").length())
            assertEquals(3, root.listFiles()!!.size)
        } finally { root.deleteRecursively() }
    }
    @Test fun concurrentWritesWithSameExpectedDigestCannotBothSucceed() {
        val root = Files.createTempDirectory("pangdu-conflict").toFile()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            root.resolve("state.txt").writeText("original")
            val expected = ScopedFiles.hash(root.resolve("state.txt"))
            val gate = java.util.concurrent.CountDownLatch(1)
            val jobs = listOf("first", "second").map { content -> pool.submit<Boolean> {
                gate.await()
                runCatching { ScopedFiles.execute(root, JSONObject().put("action", "write").put("path", "state.txt").put("text", content).put("expected_sha256", expected)) }.isSuccess
            } }
            gate.countDown()
            assertEquals(1, jobs.count { it.get(5, java.util.concurrent.TimeUnit.SECONDS) })
        } finally { pool.shutdownNow(); root.deleteRecursively() }
    }
    @Test fun invalidUtf8CannotBeReadOrAppendedAsText() {
        val root = Files.createTempDirectory("pangdu-binary").toFile()
        try {
            val file = root.resolve("binary.bin"); val original = byteArrayOf(0xc3.toByte(), 0x28)
            file.writeBytes(original)
            val expected = ScopedFiles.hash(file)
            assertTrue(runCatching { ScopedFiles.execute(root, JSONObject().put("action", "read").put("path", file.name)) }.isFailure)
            assertTrue(runCatching { ScopedFiles.execute(root, JSONObject().put("action", "append").put("path", file.name).put("text", "text").put("expected_sha256", expected)) }.isFailure)
            assertArrayEquals(original, file.readBytes())
            assertEquals(expected, ScopedFiles.execute(root, JSONObject().put("action", "inspect").put("path", file.name)).getString("sha256"))
            assertTrue(runCatching { Utf8Text.decode(byteArrayOf(0)) }.isFailure)
        } finally { root.deleteRecursively() }
    }
}
