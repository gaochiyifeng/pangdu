package cn.pocket.assistant.feedback

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

/** Serializes encrypted writes and submissions; a receipt and the cleared draft commit atomically. */
internal class FeedbackRepository(
    private val persistence: FeedbackPersistence,
    private val api: FeedbackApi,
    private val appVersion: String,
    private val osVersion: String
) {
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(FeedbackUiState())
    val state = mutableState.asStateFlow()

    suspend fun load() = mutex.withLock {
        if (!state.value.loading && state.value.writable) return@withLock
        try {
            val saved = withContext(Dispatchers.IO) { persistence.load() }
            mutableState.value = FeedbackUiState(loading = false, writable = true, draft = saved.draft, receipts = saved.receipts)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            mutableState.value = state.value.copy(loading = false, writable = false,
                error = "本地反馈记录暂时无法解密，已保留原文件。请重新打开应用后重试。")
        }
    }

    suspend fun edit(kind: String? = null, message: String? = null, contact: String? = null, includeSystemInfo: Boolean? = null) = mutex.withLock {
        val before = state.value
        if (!before.writable || before.submitting) return@withLock
        val old = before.draft
        var next = old.copy(kind = kind?.takeIf { it in feedbackKinds } ?: old.kind,
            message = message?.take(4000) ?: old.message, contact = contact?.take(200) ?: old.contact,
            includeSystemInfo = includeSystemInfo ?: old.includeSystemInfo)
        if (next == old) return@withLock
        if (old.attemptedVersion != null) next = next.copy(clientRequestId = UUID.randomUUID().toString(), attemptedVersion = null, attemptedOsVersion = null)
        mutableState.value = before.copy(draft = next, notice = "", error = "")
        try { persist(FeedbackStored(next, before.receipts)) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { mutableState.value = state.value.copy(error = "草稿尚未保存，请检查手机存储后重试；内容仍保留在此页。") }
    }

    suspend fun submit() {
        // Capture under the lock, release during HTTP so cancellation and UI remain responsive.
        val draft = mutex.withLock {
            val current = state.value
            if (!current.writable || current.submitting || current.refreshingId != null) return
            try { current.draft.validate() }
            catch (error: FeedbackException) { mutableState.value = current.copy(error = error.message.orEmpty()); return }
            val frozen = if (current.draft.attemptedVersion != null) current.draft else current.draft.copy(
                attemptedVersion = appVersion.take(80), attemptedOsVersion = if (current.draft.includeSystemInfo) osVersion.take(80) else null)
            mutableState.value = current.copy(draft = frozen, submitting = true, notice = "", error = "")
            try { persist(FeedbackStored(frozen, current.receipts)) }
            catch (cancelled: CancellationException) { mutableState.value = state.value.copy(submitting = false); throw cancelled }
            catch (_: Exception) {
                mutableState.value = state.value.copy(submitting = false, error = "无法安全保存草稿，暂未发送。请检查手机存储后重试。")
                return
            }
            frozen
        }
        try {
            val receipt = api.submit(draft)
            mutex.withLock {
                val receipts = (listOf(receipt) + state.value.receipts.filter { it.id != receipt.id }).take(MAX_FEEDBACK_RECEIPTS)
                val next = FeedbackStored(FeedbackDraft(kind = draft.kind), receipts)
                try { persist(next) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) {
                    mutableState.value = state.value.copy(submitting = false,
                        error = "服务器已收到，但回执未能保存。草稿已保留，请重试恢复同一回执。")
                    return
                }
                mutableState.value = state.value.copy(draft = next.draft, receipts = receipts, submitting = false,
                    notice = "已收到 · 回执 ${receipt.id}", error = "")
            }
        } catch (cancelled: CancellationException) {
            mutableState.value = state.value.copy(submitting = false)
            throw cancelled
        } catch (error: Exception) {
            mutableState.value = state.value.copy(submitting = false, error = if (error is FeedbackException) error.message.orEmpty()
                else "提交未完成，草稿已保留，可安全重试。")
        }
    }

    suspend fun refresh(id: String) {
        val receipt = mutex.withLock {
            val current = state.value
            if (!current.writable || current.submitting || current.refreshingId != null) return
            val found = current.receipts.firstOrNull { it.id == id } ?: return
            mutableState.value = current.copy(refreshingId = id, notice = "", error = "")
            found
        }
        try {
            val latest = api.lookup(receipt)
            mutex.withLock {
                val receipts = state.value.receipts.map { if (it.id == id) latest else it }
                persist(FeedbackStored(state.value.draft, receipts))
                mutableState.value = state.value.copy(receipts = receipts, refreshingId = null, notice = "已更新处理进度")
            }
        } catch (cancelled: CancellationException) {
            mutableState.value = state.value.copy(refreshingId = null)
            throw cancelled
        } catch (error: Exception) {
            mutableState.value = state.value.copy(refreshingId = null,
                error = if (error is FeedbackException) error.message.orEmpty() else "进度查询未完成，请稍后重试。")
        }
    }

    private suspend fun persist(value: FeedbackStored) = withContext(Dispatchers.IO) { persistence.save(value) }
}
