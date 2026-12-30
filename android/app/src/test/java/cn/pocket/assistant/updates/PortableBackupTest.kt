package cn.pocket.assistant.updates

import cn.pocket.assistant.*
import cn.pocket.assistant.core.*
import org.junit.Assert.*
import org.junit.Test

class PortableBackupTest {
    private val password = "仅限本地测试！example".toCharArray()
    private val key = "secret-connection::private-model"
    private val sample = StoredState(
        connections = listOf(SavedConnection(Connection("secret-connection", "private-platform", "private-name",
            "https://example.invalid", "private-key", Protocol.GEMINI))),
        sessions = mapOf(key to listOf(
            Turn("user", "你好 🌏", native = "private-native"),
            Turn("tool", "private-response"),
            Turn("assistant", "private-note", internalNote = true),
            Turn("user", "private-image", imageDataUrl = "data:private-data"),
            Turn("assistant", "回复", card = "private-card", attachmentText = "private-attachment")
        )),
        memories = listOf("private-memory"),
        archivedConversationKeys = setOf(key),
        projects = listOf(LocalProject("original", "项目A")),
        conversationProjects = mapOf(key to "original"),
        conversationUpdatedAt = mapOf(key to 12345L))
    private val batch = PortableBackup.collect(sample, mapOf(key to "未发送"))

    @Test fun encryptedRoundTripContainsOnlySelectedText() {
        val encrypted = batch.encrypted(password)
        assertFalse(String(encrypted).contains("未发送"))
        val raw = String(BackupCipher.decrypt(encrypted, password))
        assertFalse(raw.contains("private-"))
        assertFalse(raw.contains("secret-connection"))
        val merged = PortableBackup.open(encrypted, password).merge(StoredState())
        val restored = merged.state
        val newKey = restored.sessions.keys.single()
        assertEquals(1, merged.added)
        assertEquals(1, merged.drafts)
        assertEquals(1, merged.archived)
        assertEquals(listOf(Turn("user", "你好 🌏"), Turn("assistant", "回复")), restored.sessions[newKey])
        assertEquals("未发送", restored.restoredDrafts[newKey])
        assertEquals("项目A", ProjectState.projectFor(restored, newKey)?.name)
        assertEquals(12345L, restored.conversationUpdatedAt[newKey])
        assertEquals(setOf(newKey), restored.readOnlyConversationKeys)
        assertEquals(2, restored.conversationContextStarts[newKey])
        assertEquals(listOf(newKey), ConversationState.list(restored, true))
        assertNull(ConversationState.route(restored, newKey))
        assertTrue(restored.connections.isEmpty())
        assertEquals(restored, StateJson.decode(StateJson.encode(restored)))
    }

    @Test fun replayAfterDraftSentKeepsLocalTextAndDoesNotRestoreDraft() {
        val first = batch.merge(StoredState()).state
        val id = first.sessions.keys.single()
        val edited = first.copy(restoredDrafts = emptyMap(), sessions = mapOf(id to listOf(Turn("user", "已发送"))))
        val second = batch.merge(edited)
        assertFalse(second.changed)
        assertEquals(1, second.skipped)
        assertEquals(edited, second.state)
        assertFalse(batch.merge(sample).changed)
    }

    @Test fun oldFormatWithoutDraftFieldStillLoadsAndOrphanIsDiscarded() {
        val old = StateJson.encode(StoredState())
        assertFalse(old.contains("restoredDrafts"))
        assertTrue(StateJson.decode(old).restoredDrafts.isEmpty())
        val missing = sample.copy(restoredDrafts = mapOf("deleted" to "stale"))
        assertTrue(StateJson.decode(StateJson.encode(missing)).restoredDrafts.isEmpty())
    }

    @Test fun preservesSelectionAndMergesNormalizedProjectName() {
        val target = StoredState(
            projects = listOf(LocalProject("existing", "项目a")), selectedProjectFilter = "existing",
            sessions = mapOf("local" to listOf(Turn("user", "保留"))), activeConversationKey = "local",
            selectedModel = "local-model", selectedConnection = "local-connection")
        val restored = batch.merge(target).state
        assertEquals(target.projects, restored.projects)
        assertEquals("existing", restored.conversationProjects.values.single())
        assertEquals("existing", restored.selectedProjectFilter)
        assertEquals("local", restored.activeConversationKey)
        assertEquals("local-model", restored.selectedModel)
        assertEquals("local-connection", restored.selectedConnection)
        assertEquals(target.sessions["local"], restored.sessions["local"])
    }

    @Test fun draftOnlyIsVisibleWithoutDraftInHistory() {
        val merge = PortableBackup.collect(StoredState(), mapOf(null to "待修改")).merge(StoredState())
        val id = ConversationState.list(merge.state, false).single()
        assertFalse(merge.state.sessions.getValue(id).any { it.text.contains("待修改") })
        assertEquals("待修改", merge.state.restoredDrafts[id])
    }

    @Test fun replayPreservesLocalRenameOrRemovalWithoutCreatingAnEmptyProject() {
        val first = batch.merge(StoredState()).state
        val project = first.projects.single().id
        val renamed = ProjectState.rename(first, project, "本机新名称")
        val deleted = ProjectState.delete(first, project)
        val full = renamed.copy(projects = renamed.projects +
            List(ProjectState.MAX_PROJECTS - 1) { LocalProject("id$it", "本机项目$it") })
        for (local in listOf(renamed, deleted, full)) {
            val repeated = batch.merge(local)
            assertFalse(repeated.changed)
            assertEquals(1, repeated.skipped)
            assertEquals(0, repeated.addedProjects)
            assertEquals(local, repeated.state)
        }
    }

    @Test fun partialReplayRestoresNewChatsAndIntentionallyEmptyProjects() {
        val first = batch.merge(StoredState()).state
        val renamed = ProjectState.rename(first, first.projects.single().id, "新版项目")
        val expanded = sample.copy(
            projects = sample.projects + LocalProject("empty", "空项目"),
            sessions = sample.sessions + ("fresh" to listOf(Turn("user", "新对话"))),
            conversationProjects = sample.conversationProjects + ("fresh" to "original")
        )
        val updated = PortableBackup.collect(expanded, emptyMap())
        val merged = updated.merge(renamed)
        assertEquals(1, merged.added)
        assertEquals(1, merged.skipped)
        assertEquals(2, merged.addedProjects)
        val oldKey = first.sessions.keys.single()
        val newKey = merged.state.sessions.keys.single { it != oldKey }
        assertEquals("新版项目", ProjectState.projectFor(merged.state, oldKey)?.name)
        assertEquals("项目A", ProjectState.projectFor(merged.state, newKey)?.name)
        assertEquals("未发送", merged.state.restoredDrafts[oldKey])
        assertTrue(merged.state.projects.any { it.name == "空项目" })
        assertFalse(updated.merge(merged.state).changed)
    }

    @Test fun legacyPlainMarkdownOnlyImportsMessagesOnce() {
        val file = "# 胖嘟对话记录\n\n### 用户\n\n你好\n\n### 胖嘟\n\n内容\n\n第二段\n\n"
        val first = PortableBackup.legacyMarkdown(file.toByteArray()).merge(StoredState()).state
        val second = PortableBackup.legacyMarkdown(file.replace("\n", "\r\n").toByteArray()).merge(first)
        assertEquals(listOf(Turn("user", "你好"), Turn("assistant", "内容\n\n第二段")), first.sessions.values.single())
        assertFalse(second.changed)
        listOf("任意文件", "# 胖嘟对话记录\n\n（暂无消息）", "### 用户\n\n文字").forEach {
            assertThrows(IllegalArgumentException::class.java) { PortableBackup.legacyMarkdown(it.toByteArray()) }
        }
    }

    @Test fun sharedFilenameAndPastedTextUseSameIdentityAsTheFile() {
        val body = "# 胖嘟对话记录\n\n### 用户\n\n内容\n\n### 胖嘟\n\n答复\n\n"
        val first = PortableBackup.legacyMarkdown(body.toByteArray()).merge(StoredState()).state
        for (prefix in listOf("胖嘟对话记录.md\n", "\uFEFF胖嘟对话记录.md\n\n")) {
            val shared = PortableBackup.previewPaste((prefix + body).replace("\n", "\r\n"))
            assertEquals(2, shared.size)
            assertEquals("用户", shared.speaker(0))
            assertEquals("答复", shared.text(1))
            assertEquals(1, shared.build(emptySet()).merge(first).skipped)
        }
        assertThrows(IllegalArgumentException::class.java) { PortableBackup.previewPaste("other.md\n$body") }
    }

    @Test fun mergeMistakenHeadersRestoresVerbatimTextAndKeepsDedupe() {
        val body = "# 胖嘟对话记录\n\n### 用户\n\n问\n\n### 胖嘟\n\n开头\n### 用户\n\n中间\n\n### 胖嘟\n\n结尾\n\n"
        val preview = PortableBackup.previewPaste(body)
        assertEquals(4, preview.size)
        val merged = preview.build(setOf(2, 3)).merge(StoredState()).state
        assertEquals(listOf(Turn("user", "问"), Turn("assistant", "开头\n### 用户\n\n中间\n\n### 胖嘟\n\n结尾")),
            merged.sessions.values.single())
        assertFalse(preview.build(emptySet()).merge(merged).changed)
        assertEquals(4, preview.build(emptySet()).merge(StoredState()).state.sessions.values.single().size)
        assertThrows(IllegalArgumentException::class.java) { preview.build(setOf(0)) }
        assertThrows(IllegalArgumentException::class.java) { preview.build(setOf(4)) }
    }

    @Test fun legacyInputLimitsAndBadEncodingAreRejected() {
        val header = "# 胖嘟对话记录\n\n### 用户\n\n"
        assertThrows(IllegalArgumentException::class.java) {
            PortableBackup.previewPaste(header + "x".repeat(PortableBackup.MAX_PASTE_CHARS))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PortableBackup.previewLegacy(ByteArray(BackupCipher.MAX_PAYLOAD + 1))
        }
        assertThrows(java.nio.charset.CharacterCodingException::class.java) {
            PortableBackup.previewLegacy(header.toByteArray() + byteArrayOf(-1))
        }
    }

    @Test fun refusesCorruptOrWrongPasswordAndUsesFreshNonce() {
        val data = batch.encrypted(password)
        assertFalse(data.contentEquals(batch.encrypted(password)))
        assertThrows(Exception::class.java) { PortableBackup.open(data, "another-password".toCharArray()) }
        for (offset in listOf(0, 8, data.lastIndex)) {
            val damaged = data.copyOf().apply { this[offset] = (this[offset].toInt() xor 3).toByte() }
            assertThrows(Exception::class.java) { PortableBackup.open(damaged, password) }
        }
        assertThrows(Exception::class.java) { PortableBackup.open(data.copyOf(12), password) }
        assertThrows(IllegalArgumentException::class.java) { batch.encrypted("abc".toCharArray()) }
    }

    @Test fun boundsInputAndRejectsInvalidDecodedLength() {
        val bytes = ByteArray(BackupCipher.MAX_PAYLOAD + 1024)
        assertThrows(IllegalArgumentException::class.java) { BackupCipher.read(bytes.inputStream()) }
        val forged = BackupCipher.encrypt(byteArrayOf(127, -1, -1, -1), password)
        assertThrows(IllegalArgumentException::class.java) { PortableBackup.open(forged, password) }
    }

    @Test fun fullProjectStoreFailsBeforeAnyMutation() {
        val full = StoredState(projects = List(ProjectState.MAX_PROJECTS) { LocalProject("id$it", "现有$it") })
        assertThrows(IllegalArgumentException::class.java) { batch.merge(full) }
        assertTrue(full.sessions.isEmpty())
        assertEquals(ProjectState.MAX_PROJECTS, full.projects.size)
    }
}
