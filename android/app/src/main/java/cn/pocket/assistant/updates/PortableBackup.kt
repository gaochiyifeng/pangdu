package cn.pocket.assistant.updates

import cn.pocket.assistant.ProjectState
import cn.pocket.assistant.StoredState
import cn.pocket.assistant.core.Turn
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.text.Normalizer

/** An allow-list, deliberately independent from StateJson, tool records, account and device state. */
internal class PortableBackup private constructor(
    private val projects: List<String>,
    private val chats: List<Chat>
) {
    private class Chat(val id: String, val project: Int, val archived: Boolean,
        val updated: Long, val text: List<Turn>, val draft: String)

    val summary get() = "项目 " + projects.size + " · 对话 " + chats.size + " · 消息 " +
        chats.sumOf { it.text.size } + "\n归档 " + chats.count { it.archived } +
        " · 草稿 " + chats.count { it.draft.isNotBlank() }

    init {
        require(chats.isNotEmpty() || projects.isNotEmpty())
        require(projects.size <= ProjectState.MAX_PROJECTS && chats.size <= MAX_CHATS)
        require(projects.distinctBy(::nameKey).size == projects.size)
        require(chats.distinctBy { it.id }.size == chats.size)
        require(chats.sumOf { it.text.size.toLong() } <= MAX_MESSAGES)
        projects.forEach { ProjectState.validateName(StoredState(), it) }
        chats.forEach {
            require(it.project in -1 until projects.size && it.updated >= 0 && validId.matches(it.id))
            require(it.text.isNotEmpty() || it.draft.isNotBlank())
        }
    }

    class Merge(val state: StoredState, val added: Int, val skipped: Int,
        val addedProjects: Int, val archived: Int, val drafts: Int) {
        val changed get() = added + addedProjects > 0
        val summary get() = "新增项目 $addedProjects 个，对话 $added 条（归档 $archived 条，草稿 $drafts 份），跳过已有对话 $skipped 条。"
    }

    /** Insert-only: a previously imported chat keeps all subsequent edits, including sent drafts. */
    fun merge(before: StoredState): Merge {
        var state = before
        val existing = before.sessions.keys.mapTo(hashSetOf(), ::identity)
        val fresh = chats.filterNot { it.id in existing }
        val referenced = chats.mapTo(hashSetOf()) { it.project }
        val needed = fresh.mapTo(hashSetOf()) { it.project }
        // Replaying a backup must not recreate an old project name after a local rename or
        // deletion. Keep intentionally empty projects and projects needed by new chats.
        val projectIds = mutableMapOf<Int, String>()
        projects.forEachIndexed { index, name ->
            if (index in referenced && index !in needed) return@forEachIndexed
            projectIds[index] = state.projects.find { nameKey(it.name) == nameKey(name) }?.id ?: run {
                state = ProjectState.create(state, name)
                state.projects.last().id
            }
        }
        val sessions = before.sessions.toMutableMap()
        val archived = before.archivedConversationKeys.toMutableSet()
        val groups = before.conversationProjects.toMutableMap()
        val times = before.conversationUpdatedAt.toMutableMap()
        val starts = before.conversationContextStarts.toMutableMap()
        val readOnly = before.readOnlyConversationKeys.toMutableSet()
        val drafts = before.restoredDrafts.toMutableMap()
        for (chat in fresh) {
            val key = PREFIX + chat.id
            val turns = chat.text.ifEmpty { listOf(Turn("assistant", "已恢复一份草稿，尚未发送。")) }
            sessions[key] = turns
            if (chat.archived) archived += key
            if (chat.project >= 0) groups[key] = projectIds.getValue(chat.project)
            if (chat.draft.isNotBlank()) drafts[key] = chat.draft
            times[key] = chat.updated
            starts[key] = turns.size
            readOnly += key
        }
        return Merge(state.copy(selectedProjectFilter = before.selectedProjectFilter,
            sessions = sessions, archivedConversationKeys = archived, conversationProjects = groups,
            conversationUpdatedAt = times, conversationContextStarts = starts,
            readOnlyConversationKeys = readOnly, restoredDrafts = drafts),
            fresh.size, chats.size - fresh.size, state.projects.size - before.projects.size,
            fresh.count { it.archived }, fresh.count { it.draft.isNotBlank() })
    }

    fun encrypted(password: CharArray): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            fun string(value: String) {
                require(value.length <= BackupCipher.MAX_PAYLOAD)
                val encoded = value.encodeToByteArray(throwOnInvalidSequence = true)
                require(bytes.size() + encoded.size + 4 <= BackupCipher.MAX_PAYLOAD)
                out.writeInt(encoded.size)
                out.write(encoded)
            }
            out.writeInt(projects.size)
            projects.forEach(::string)
            out.writeInt(chats.size)
            for (chat in chats) {
                string(chat.id)
                out.writeInt(chat.project)
                out.writeBoolean(chat.archived)
                out.writeLong(chat.updated)
                string(chat.draft)
                out.writeInt(chat.text.size)
                for (turn in chat.text) {
                    out.writeBoolean(turn.role == "user")
                    string(turn.text)
                }
            }
        }
        val plain = bytes.toByteArray()
        return try { BackupCipher.encrypt(plain, password) } finally { plain.fill(0) }
    }

    /** Keep offsets in the original export so a false speaker heading can be restored verbatim. */
    class LegacyConversation internal constructor(
        private val id: String, private val body: String, private val headers: List<MatchResult>
    ) {
        val size get() = headers.size
        fun speaker(index: Int) = headers[index].groupValues[1]
        fun text(index: Int): String = body.substring(headers[index].range.last + 1,
            headers.getOrNull(index + 1)?.range?.first ?: body.length).trim()

        fun build(joinPrevious: Set<Int>): PortableBackup {
            require(joinPrevious.all { it in 1 until size })
            val starts = headers.indices.filterNot { it in joinPrevious }
            val turns = starts.mapIndexed { i, start ->
                val end = starts.getOrNull(i + 1)?.let { headers[it].range.first } ?: body.length
                val text = body.substring(headers[start].range.last + 1, end).trim()
                require(text.isNotEmpty())
                Turn(if (speaker(start) == "用户") "user" else "assistant", text)
            }
            // The identity follows the source, independent of file share prefixes and review edits.
            return PortableBackup(emptyList(), listOf(Chat(id, -1, false, System.currentTimeMillis(), turns, "")))
        }
    }

    companion object {
        private const val PREFIX = "import_"
        private const val MAX_CHATS = 5_000
        private const val MAX_MESSAGES = 40_000
        private val validId = Regex("[0-9a-f]{64}")
        private fun nameKey(value: String) = Normalizer.normalize(value.trim(), Normalizer.Form.NFKC)
            .replace(Regex(" +"), " ").lowercase()
        private fun digest(value: String) = java.math.BigInteger(1, MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray())).toString(16).padStart(64, '0')
        private fun identity(key: String): String {
            val id = key.removePrefix(PREFIX)
            return if (key.startsWith(PREFIX) && validId.matches(id)) id else digest("chat/" + key)
        }

        fun collect(state: StoredState, drafts: Map<String?, String>): PortableBackup {
            val projects = state.projects.map { it.name }
            val records = state.sessions.mapNotNull { (key, turns) ->
                val visible = turns.filter {
                    !it.internalNote && it.imageDataUrl == null && it.text.isNotBlank() &&
                        (it.role == "user" || it.role == "assistant")
                }.map { Turn(it.role, it.text) }
                val draft = drafts[key].orEmpty()
                if (visible.isEmpty() && draft.isBlank()) return@mapNotNull null
                Chat(identity(key), state.projects.indexOfFirst { it.id == state.conversationProjects[key] },
                    key in state.archivedConversationKeys, state.conversationUpdatedAt[key]?.coerceAtLeast(0) ?: 0,
                    visible, draft)
            }.toMutableList()
            drafts[null]?.takeIf(String::isNotBlank)?.let {
                records += Chat(digest("draft/" + it), -1, false, 0L, emptyList(), it)
            }
            return PortableBackup(projects, records)
        }

        fun open(bytes: ByteArray, password: CharArray): PortableBackup {
            val plain = BackupCipher.decrypt(bytes, password)
            return try {
                val data = DataInputStream(plain.inputStream())
                fun count(limit: Int) = data.readInt().also { require(it in 0..limit) }
                fun string(max: Int = BackupCipher.MAX_PAYLOAD): String {
                    val length = count(minOf(data.available() - 4, max))
                    return ByteArray(length).also(data::readFully).decodeToString(throwOnInvalidSequence = true)
                }
                fun flag() = data.readUnsignedByte().also { require(it <= 1) } == 1
                val projects = List(count(ProjectState.MAX_PROJECTS)) { string(ProjectState.MAX_NAME * 4) }
                var remaining = MAX_MESSAGES
                val chats = List(count(MAX_CHATS)) {
                    val id = string(64)
                    val project = data.readInt()
                    val archived = flag()
                    val time = data.readLong()
                    val draft = string()
                    val text = List(count(remaining).also { remaining -= it }) {
                        Turn(if (flag()) "user" else "assistant", string().also { require(it.isNotBlank()) })
                    }
                    Chat(id, project, archived, time, text, draft)
                }
                require(data.available() == 0)
                PortableBackup(projects, chats)
            } finally {
                plain.fill(0)
            }
        }

        /** Legacy single-chat export. It has no IDs, native blocks, author authentication or files. */
        fun legacyMarkdown(bytes: ByteArray): PortableBackup = previewLegacy(bytes).build(emptySet())

        const val MAX_PASTE_CHARS = 100_000

        fun previewPaste(value: String): LegacyConversation {
            require(value.length in 1..MAX_PASTE_CHARS)
            val bytes = value.encodeToByteArray(throwOnInvalidSequence = true)
            return try { previewLegacy(bytes) } finally { bytes.fill(0) }
        }

        fun previewLegacy(bytes: ByteArray): LegacyConversation {
            require(bytes.size in 1..BackupCipher.MAX_PAYLOAD)
            val input = bytes.decodeToString(throwOnInvalidSequence = true)
                .removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').trimEnd()
            val filename = "胖嘟对话记录.md\n"
            val raw = if (input.startsWith(filename)) input.removePrefix(filename).trimStart('\n')
                .removePrefix("\uFEFF") else input
            val heading = "# 胖嘟对话记录\n\n"
            require(raw.startsWith(heading))
            val body = raw.removePrefix(heading)
            val headers = Regex("(?m)^### (用户|胖嘟)\n\n").findAll(body).take(MAX_MESSAGES + 1).toList()
            require(headers.size in 1..MAX_MESSAGES && headers.first().range.first == 0)
            return LegacyConversation(digest("markdown/" + raw), body, headers)
        }
    }
}
