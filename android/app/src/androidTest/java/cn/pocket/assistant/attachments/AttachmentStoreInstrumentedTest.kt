package cn.pocket.assistant.attachments

import android.content.ContentProvider
import android.content.ContentValues
import android.content.ContextWrapper
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.StateJson
import cn.pocket.assistant.StoredState
import cn.pocket.assistant.core.Turn
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Uses only generated test fixtures; no gallery, user documents, network, or model API. */
@RunWith(AndroidJUnit4::class)
class AttachmentStoreInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = AttachmentStore(context)
    private val created = mutableListOf<AttachmentRef>()
    private fun fixture(name: String) = Uri.parse("content://cn.pocket.assistant.test.attachment-fixtures/$name")
    private suspend fun add(name: String): AttachmentRef = store.importFile(fixture(name)).also { created += it }
    @After fun cleanup() { created.forEach(store::delete) }

    @Test fun safImageDecodesResizesPersistsAndRehydratesAfterStoreRestart(): Unit = runBlocking {
        val image = add("sample.png")
        assertEquals(AttachmentKind.IMAGE, image.kind)
        assertEquals("image/webp", image.mimeType)
        assertEquals(2048, image.width)
        assertTrue(image.height in 1364..1366)
        assertTrue(image.sizeBytes <= AttachmentLimits.MAX_IMAGE_BYTES)
        assertNotNull(store.thumbnail(image))
        val canonical = Turn("user", "", attachments = listOf(image))
        val saved = StateJson.decode(StateJson.encode(StoredState(sessions = mapOf("test" to listOf(canonical)))))
        val prepared = AttachmentStore(context).hydrate(saved.sessions.getValue("test")).single()
        assertEquals(1, prepared.attachmentImageDataUrls.size)
        assertTrue(prepared.attachmentImageDataUrls.single().startsWith("data:image/webp;base64,"))
        assertNull(prepared.imageDataUrl)
        assertEquals(canonical, saved.sessions.getValue("test").single())
    }

    @Test fun realUtf8DocumentImportsAndCorruptionStopsReplay(): Unit = runBlocking {
        val note = add("notes.md")
        val message = Turn("user", "请读附件", attachments = listOf(note))
        val prepared = store.hydrate(listOf(message)).single()
        assertTrue(prepared.attachmentText!!.contains("测试奶茶 🧋"))
        val ownedFile = File(context.filesDir, "chat-attachments/${note.id}.blob")
        val damaged = ownedFile.readBytes().also { it[0] = 0 }
        ownedFile.writeBytes(damaged)
        assertThrows(IllegalArgumentException::class.java) { runBlocking { store.hydrate(listOf(message)) } }
    }

    @Test fun brokenImageBinaryTextOversizedTextAndUnsupportedPdfAreRejected(): Unit = runBlocking {
        listOf("broken.png", "binary.txt", "oversized.txt", "document.pdf").forEach { name ->
            assertThrows(name, IllegalArgumentException::class.java) { runBlocking { store.importFile(fixture(name)) } }
        }
    }

    @Test fun fourImageFilesRespectScreenshotBudgetWithoutErasingTheirUserTurn(): Unit = runBlocking {
        val images = (1..4).map { add("sample.png") }
        val canonical = Turn("user", "比较这四张图", attachments = images)
        val initial = store.hydrate(listOf(canonical)).single()
        assertEquals(4, initial.attachmentImageDataUrls.size)
        val screenshot = Turn("user", "临时手机截图", imageDataUrl = initial.attachmentImageDataUrls.first())
        val followup = store.hydrate(listOf(canonical, screenshot))
        assertEquals(3, followup.first().attachmentImageDataUrls.size)
        assertEquals(4, followup.first().attachments.size)
        assertTrue(followup.first().attachmentText!!.contains("本轮因截图预算未重传，原附件保留"))
        assertEquals(screenshot, followup.last())
    }

    @Test fun rejectedBatchRollsBackOnlyItsNewSyntheticCopies(): Unit = runBlocking {
        val retained = add("notes.md")
        assertThrows(IllegalArgumentException::class.java) { runBlocking { store.importAll(listOf(fixture("sample.png"), fixture("broken.png")), listOf(retained)) } }
        assertTrue(store.hydrate(listOf(Turn("user", "", attachments = listOf(retained)))).single().attachmentText!!.contains("测试奶茶"))
        assertThrows(IllegalArgumentException::class.java) { runBlocking { store.importAll(List(5) { fixture("sample.png") }) } }
    }

    @Test fun pruneKeepsReferencedFilesAndIgnoresUnrelatedNamesAndDirectories(): Unit = runBlocking {
        val testRoot = File(context.cacheDir, "attachment-prune-fixture-${UUID.randomUUID()}").apply { mkdirs() }
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = testRoot
        }
        val isolatedStore = AttachmentStore(isolated)
        val keep = isolatedStore.importFile(fixture("notes.md"))
        val orphan = isolatedStore.importFile(fixture("sample.png"))
        val ownedRoot = File(testRoot, "chat-attachments")
        val partial = File(ownedRoot, "${UUID.randomUUID()}.tmp").apply { writeText("synthetic partial import") }
        val unrelated = File(ownedRoot, "not-an-attachment.txt").apply { writeText("leave alone") }
        val directory = File(ownedRoot, "${UUID.randomUUID()}.blob").apply { mkdirs() }
        val child = File(directory, "leave-alone.txt").apply { writeText("nested synthetic fixture") }
        try {
            assertEquals(2, isolatedStore.prune(setOf(keep.id)))
            assertFalse(partial.exists())
            assertFalse(File(ownedRoot, "${orphan.id}.blob").exists())
            assertTrue(unrelated.isFile)
            assertTrue(child.isFile)
            assertTrue(isolatedStore.hydrate(listOf(Turn("user", "", attachments = listOf(keep)))).single().attachmentText!!.contains("测试奶茶"))
        } finally {
            isolatedStore.delete(keep); isolatedStore.delete(orphan)
            partial.delete(); unrelated.delete(); child.delete(); directory.delete(); ownedRoot.delete(); testRoot.delete()
        }
    }
}

