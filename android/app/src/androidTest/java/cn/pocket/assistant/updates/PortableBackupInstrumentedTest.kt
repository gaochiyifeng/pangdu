package cn.pocket.assistant.updates

import android.net.Uri
import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.ConversationState
import cn.pocket.assistant.LocalProject
import cn.pocket.assistant.ProjectState
import cn.pocket.assistant.StateJson
import cn.pocket.assistant.StoredState
import cn.pocket.assistant.core.Turn
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.GeneralSecurityException
import java.util.UUID

/**
 * Instrumentation-only synthetic stores. No assistant singleton, shared preferences, production
 * database, user documents, Keystore aliases or system permissions are read or changed here.
 */
@RunWith(AndroidJUnit4::class)
class PortableBackupInstrumentedTest {
    private class Fixture(val dir: File) {
        private val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
        private val uri = Uri.fromFile(File(dir, "export.pdbk"))
        private val state = AtomicFile(File(dir, "synthetic-state.json"))
        val pass = ("本机迁移自测-" + UUID.randomUUID()).toCharArray()

        fun write(bytes: ByteArray) {
            requireNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
        }

        fun read(): ByteArray = requireNotNull(resolver.openInputStream(uri)).use(BackupCipher::read)

        fun export(batch: PortableBackup): ByteArray {
            val bytes = batch.encrypted(pass)
            write(bytes)
            val saved = read()
            assertArrayEquals(bytes, saved)
            return saved
        }

        fun commit(snapshot: StoredState) {
            val stream = state.startWrite()
            try {
                stream.write(StateJson.encode(snapshot).toByteArray())
                state.finishWrite(stream)
            } catch (e: Throwable) {
                state.failWrite(stream)
                throw e
            }
        }

        fun reload(): StoredState = StateJson.decode(state.readFully().decodeToString())
    }

    private fun isolated(block: Fixture.() -> Unit) {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val dir = File(cache, "migration-fixture-" + UUID.randomUUID())
        check(dir.mkdir())
        val fixture = Fixture(dir)
        try { fixture.block() }
        finally {
            fixture.pass.fill('\u0000')
            // Only delete the exact private temporary directory created by this test.
            check(dir.parentFile == cache && dir.deleteRecursively())
        }
    }

    private fun sample(): PortableBackup {
        val first = "synthetic-source::model-a"
        val archived = "synthetic-source::model-b"
        val source = StoredState(
            sessions = mapOf(first to listOf(Turn("user", "测试问题 🍵"), Turn("assistant", "回复", native = "private-protocol"),
                Turn("assistant", "private-note", internalNote = true), Turn("tool", "private-result")),
                archived to listOf(Turn("user", "归档一条"))),
            archivedConversationKeys = setOf(archived),
            conversationUpdatedAt = mapOf(first to 123L, archived to 42L),
            projects = listOf(LocalProject("one", "项目甲"), LocalProject("two", "项目乙")),
            conversationProjects = mapOf(first to "one", archived to "two"), memories = listOf("private-memory"))
        return PortableBackup.collect(source, mapOf(first to "合成草稿"))
    }

    private fun target() = StoredState(
        sessions = mapOf("already-here" to listOf(Turn("user", "本机保留"))),
        projects = listOf(LocalProject("existing", "项目甲")), selectedProjectFilter = "existing",
        activeConversationKey = "already-here", selectedModel = "original-model")

    @Test fun exportPreviewConfirmReloadThenRejectDuplicateWithoutRestoringSentDraft() = isolated {
        val initial = target()
        commit(initial)
        val bytes = export(sample())
        assertFalse(bytes.decodeToString().contains("合成草稿"))
        val batch = PortableBackup.open(read(), pass)
        assertEquals("项目 2 · 对话 2 · 消息 3\n归档 1 · 草稿 1", batch.summary)
        val preview = batch.merge(reload())
        assertEquals(2, preview.added)
        assertEquals(1, preview.addedProjects)
        assertEquals(1, preview.archived)
        assertEquals(1, preview.drafts)
        assertEquals(initial, reload()) // cancelling at the preview stage requires no rollback

        val confirmed = batch.merge(reload())
        assertEquals(preview.summary, confirmed.summary)
        commit(confirmed.state)
        val restored = reload()
        assertEquals(initial.activeConversationKey, restored.activeConversationKey)
        assertEquals(initial.selectedModel, restored.selectedModel)
        assertEquals(initial.selectedProjectFilter, restored.selectedProjectFilter)
        assertEquals(initial.sessions["already-here"], restored.sessions["already-here"])
        val key = restored.restoredDrafts.keys.single()
        assertEquals("合成草稿", restored.restoredDrafts[key])
        assertEquals("existing", restored.conversationProjects[key])
        assertEquals(listOf(Turn("user", "测试问题 🍵"), Turn("assistant", "回复")), restored.sessions[key])
        assertEquals(2, restored.conversationContextStarts[key])
        val archived = ConversationState.list(restored, true).single()
        assertEquals("项目乙", ProjectState.projectFor(restored, archived)?.name)
        assertEquals(setOf(key, archived), restored.readOnlyConversationKeys)
        val json = StateJson.encode(restored)
        assertFalse(json.contains("private-"))
        assertFalse(json.contains("synthetic-source"))

        // Simulate a sent draft by committing an edited local state, then reopening the original file.
        val edited = restored.copy(restoredDrafts = emptyMap(),
            sessions = restored.sessions + (key to (restored.sessions.getValue(key) + Turn("user", "已发送"))))
        commit(edited)
        val duplicate = PortableBackup.open(read(), pass).merge(reload())
        assertFalse(duplicate.changed)
        assertEquals(2, duplicate.skipped)
        assertEquals(edited, duplicate.state)
        assertEquals(edited, reload())
    }

    @Test fun wrongPasswordTruncationAndTamperCannotReplaceExistingData() = isolated {
        val original = target()
        commit(original)
        val bytes = export(sample())
        fun mustReject(password: CharArray) {
            try {
                val batch = PortableBackup.open(read(), password)
                commit(batch.merge(reload()).state)
                fail("Invalid backup accepted")
            } catch (_: GeneralSecurityException) {
                // Authentication failed on device.
            } catch (_: IllegalArgumentException) {
                // Invalid backup header or length.
            }
            assertEquals(original, reload())
        }
        val wrong = UUID.randomUUID().toString().toCharArray()
        try { mustReject(wrong) } finally { wrong.fill('\u0000') }
        write(bytes.copyOf(12))
        mustReject(pass)
        write(bytes.clone().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })
        mustReject(pass)
        write(bytes)
        assertEquals(2, PortableBackup.open(read(), pass).merge(reload()).added)
        assertEquals(original, reload())
    }

    @Test fun reviewedLegacyTextSurvivesEncryptedMigrationAndStillDeduplicates() = isolated {
        val body = "# 胖嘟对话记录\n\n### 用户\n\n提问\n\n### 胖嘟\n\n第一段\n\n### 用户\n\n第二段\n\n"
        val preview = PortableBackup.previewPaste("胖嘟对话记录.md\r\n\r\n" + body.replace("\n", "\r\n"))
        assertEquals(3, preview.size)
        val reviewed = preview.build(setOf(2)).merge(StoredState()).state
        export(PortableBackup.collect(reviewed, emptyMap()))
        commit(PortableBackup.open(read(), pass).merge(target()).state)
        val restored = reload()
        val key = restored.readOnlyConversationKeys.single()
        assertEquals(listOf(Turn("user", "提问"), Turn("assistant", "第一段\n\n### 用户\n\n第二段")),
            restored.sessions[key])
        val repeated = PortableBackup.legacyMarkdown(body.toByteArray()).merge(restored)
        assertFalse(repeated.changed)
        assertEquals(1, repeated.skipped)
        assertEquals(restored, repeated.state)
    }
}
