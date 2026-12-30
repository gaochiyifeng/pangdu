package cn.pocket.assistant.feedback

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class FeedbackRepositoryTest {
    private class MemoryStore : FeedbackPersistence {
        var value = FeedbackStored()
        var failRead = false
        var failWrite = false
        var writes = 0
        override fun load(): FeedbackStored { if (failRead) throw IOException("private failure"); return value }
        override fun save(value: FeedbackStored) { if (failWrite) throw IOException("private failure"); this.value = value; writes++ }
    }
    private class FakeApi : FeedbackApi {
        val requests = mutableListOf<FeedbackDraft>()
        var fail = false
        var afterSubmit: () -> Unit = {}
        var wait: CompletableDeferred<Unit>? = null
        val started = CompletableDeferred<Unit>()
        override suspend fun submit(draft: FeedbackDraft): FeedbackReceipt {
            requests += draft
            started.complete(Unit)
            wait?.await()
            if (fail) throw FeedbackException("network_error", "网络连接未完成，草稿已保留。")
            afterSubmit()
            return FeedbackReceipt("fb_same", "private-receipt-token-123456", "received", "2026-11-10T00:00:00Z", summary = draft.message)
        }
        override suspend fun lookup(receipt: FeedbackReceipt) = receipt.copy(status = "done", reply = "已完成")
    }
    private fun repository(store: MemoryStore, api: FakeApi, version: String = "0.012") = FeedbackRepository(store, api, version, "Android 16 (API 36)")

    @Test fun timeoutThenRestartRetriesSameIdAndFrozenMetadata() = runBlocking {
        val store = MemoryStore()
        val api = FakeApi().apply { fail = true }
        val first = repository(store, api)
        first.load()
        first.edit(message = "希望语音互动能增加更多音色选择", includeSystemInfo = true)
        first.submit()
        assertTrue(first.state.value.error.isNotEmpty())
        assertEquals("希望语音互动能增加更多音色选择", store.value.draft.message)
        val restarted = repository(store, api, "0.013")
        restarted.load()
        api.fail = false
        restarted.submit()
        assertEquals(api.requests[0].clientRequestId, api.requests[1].clientRequestId)
        assertEquals(api.requests[0].payload().toString(), api.requests[1].payload().toString())
        assertEquals("0.012", api.requests[1].attemptedVersion)
        assertEquals(1, store.value.receipts.size)
        assertEquals("", restarted.state.value.draft.message)
        assertFalse(restarted.state.value.draft.includeSystemInfo)
    }

    @Test fun editingAttemptedDraftCreatesNewId() = runBlocking {
        val store = MemoryStore()
        val api = FakeApi().apply { fail = true }
        val repo = repository(store, api)
        repo.load()
        repo.edit(message = "希望桌面宠物能增加更多互动动作")
        repo.submit()
        val previous = store.value.draft.clientRequestId
        repo.edit(message = "希望桌面宠物能增加更多互动动作和音效")
        assertNotEquals(previous, store.value.draft.clientRequestId)
        assertNull(store.value.draft.attemptedVersion)
        val changedId = store.value.draft.clientRequestId
        repo.edit(contact = "me@example.com")
        assertEquals(changedId, store.value.draft.clientRequestId)
    }

    @Test fun localWriteFailurePreventsNetworkSubmission() = runBlocking {
        val store = MemoryStore()
        val api = FakeApi()
        val repo = repository(store, api)
        repo.load()
        repo.edit(message = "希望桌面宠物能增加更多互动动作")
        store.failWrite = true
        repo.submit()
        assertTrue(api.requests.isEmpty())
        assertFalse(repo.state.value.submitting)
        assertTrue(repo.state.value.error.contains("暂未发送"))
    }

    @Test fun receiptWriteFailureKeepsDraftAndRetryRecoversReceipt() = runBlocking {
        val store = MemoryStore()
        val api = FakeApi().apply { afterSubmit = { store.failWrite = true } }
        val repo = repository(store, api)
        repo.load()
        repo.edit(message = "希望桌面宠物能增加更多互动动作")
        repo.submit()
        val original = api.requests.single().clientRequestId
        assertTrue(store.value.receipts.isEmpty())
        assertEquals(original, store.value.draft.clientRequestId)
        assertTrue(repo.state.value.error.contains("服务器已收到"))
        store.failWrite = false
        api.afterSubmit = {}
        repo.submit()
        assertEquals(original, api.requests.last().clientRequestId)
        assertEquals("", store.value.draft.message)
        assertEquals(1, store.value.receipts.size)
    }

    @Test fun unreadableStoreIsNotOverwritten() = runBlocking {
        val store = MemoryStore().apply { failRead = true }
        val api = FakeApi()
        val repo = repository(store, api)
        repo.load()
        repo.edit(message = "希望桌面宠物能增加更多互动动作")
        repo.submit()
        assertFalse(repo.state.value.writable)
        assertEquals(0, store.writes)
        assertTrue(api.requests.isEmpty())
    }

    @Test fun secondTapCannotCreateConcurrentSubmission() = runBlocking {
        val store = MemoryStore()
        val gate = CompletableDeferred<Unit>()
        val api = FakeApi().apply { wait = gate }
        val repo = repository(store, api)
        repo.load()
        repo.edit(message = "希望桌面宠物能增加更多互动动作")
        val first = launch { repo.submit() }
        api.started.await()
        repo.submit()
        repo.edit(message = "执行中的提交不应该允许被修改内容")
        assertEquals(1, api.requests.size)
        assertEquals("希望桌面宠物能增加更多互动动作", repo.state.value.draft.message)
        gate.complete(Unit)
        first.join()
        assertEquals(1, store.value.receipts.size)
    }

    @Test fun refreshPersistsStatusAndReply() = runBlocking {
        val store = MemoryStore()
        val api = FakeApi()
        val repo = repository(store, api)
        repo.load()
        repo.edit(message = "希望桌面宠物能增加更多互动动作")
        repo.submit()
        repo.edit(message = "另外一个尚未提交的新建议草稿")
        repo.refresh("fb_same")
        assertEquals("done", store.value.receipts.single().status)
        assertEquals("已完成", store.value.receipts.single().reply)
        assertEquals("另外一个尚未提交的新建议草稿", store.value.draft.message)
    }

    @Test fun codecRoundTripsDraftReceiptAndPrivateToken() {
        val source = FeedbackStored(FeedbackDraft(message = "希望桌面宠物能增加更多互动动作", attemptedVersion = "0.012"),
            listOf(FeedbackReceipt("fb_123", "token-1234567890123456", "planned", "2026-11-10T00:00:00Z", reply = "正在安排")))
        assertEquals(source, FeedbackCodec.decode(FeedbackCodec.encode(source)))
        assertFalse(source.receipts.single().toString().contains("token-123"))
    }
}
