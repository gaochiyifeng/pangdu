package cn.pocket.assistant

import android.app.NotificationManager
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.runtime.MutableState
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.ModelInfo
import cn.pocket.assistant.core.Protocol
import cn.pocket.assistant.core.RelayClient
import cn.pocket.assistant.core.Turn
import cn.pocket.assistant.context.ContextOptions
import cn.pocket.assistant.context.ContextPreferences
import cn.pocket.assistant.tasks.TaskToolGroups
import cn.pocket.assistant.tasks.TaskTrace
import cn.pocket.assistant.tasks.TaskRuntime
import cn.pocket.assistant.usage.UsageLedger
import cn.pocket.assistant.voice.VoiceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Uses the real application VM, TaskService, device-info executor and encrypted history writer.
 * Reflection is confined to this test: only the relay, usage tracker and fixture state are replaced.
 * The interceptor never calls chain.proceed; HTTPS is retained and no socket is opened.
 * Runs only on an otherwise empty debug emulator and restores the prior state through the real writer.
 */
@RunWith(AndroidJUnit4::class)
class TaskExecutionPauseInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val vm get() = (context.applicationContext as PangduApplication).assistant
    private val notifications get() = context.getSystemService(NotificationManager::class.java)

    @Test fun modelContextIsSharedWhileConversationHistoryAndReasoningStayIsolated(): Unit = runBlocking {
        withFixture(Script()) { _, firstKey ->
            withContext(Dispatchers.Main) {
                val saved = vm.data.connections.single()
                val connection = saved.connection.copy(effortMapping = mapOf("low" to "low", "high" to "high"))
                val first = saved.models.single()
                val firstHistory = listOf(Turn("user", "first conversation only"))
                delegate<StoredState>("data").value = vm.data.copy(connections = listOf(saved.copy(connection = connection,
                    models = listOf(first, first.copy(id = "second-model")))), sessions = vm.data.sessions + (firstKey to firstHistory))
                val otherModelDefaults = vm.contextOptions(connection.id, "second-model")
                vm.setReasoning("low")
                vm.saveContextOptions(connection.id, first.id, ContextOptions(8192, false))
                val before = vm.contextPreview()!!.second
                vm.draft = "x".repeat(1500)
                assertTrue(vm.contextPreview()!!.second > before)
                vm.draft = ""
                vm.newChat()
                val secondKey = vm.data.activeConversationKey!!
                assertNotEquals(firstKey, secondKey)
                assertEquals("auto", vm.effort)
                assertTrue(vm.data.sessions.getValue(secondKey).isEmpty())
                assertEquals(ContextOptions(8192, false), vm.contextOptions(connection.id, first.id))
                val secondHistory = listOf(Turn("user", "second conversation only"))
                delegate<StoredState>("data").value = vm.data.copy(sessions = vm.data.sessions + (secondKey to secondHistory))
                vm.setReasoning("high")
                vm.saveContextOptions(connection.id, first.id, ContextOptions(16384, true, 75))
                assertTrue(vm.openConversation(firstKey))
                assertEquals("low", vm.effort)
                assertEquals(ContextOptions(16384, true, 75), vm.contextOptions(connection.id, first.id))
                assertEquals(firstHistory, vm.data.sessions.getValue(firstKey))
                vm.select(connection.id, "second-model")
                assertEquals(firstKey, vm.data.activeConversationKey)
                assertEquals("auto", vm.effort)
                assertEquals(otherModelDefaults, vm.contextOptions(connection.id, "second-model"))
                assertEquals(firstHistory, vm.data.sessions.getValue(firstKey))
                vm.select(connection.id, first.id)
                assertEquals("low", vm.effort)
                assertEquals(ContextOptions(16384, true, 75), vm.contextOptions(connection.id, first.id))
                assertTrue(vm.openConversation(secondKey))
                assertEquals("high", vm.effort)
                assertEquals(ContextOptions(16384, true, 75), vm.contextOptions(connection.id, first.id))
                assertEquals(secondHistory, vm.data.sessions.getValue(secondKey))
                flushVm()
                val disk = withContext(Dispatchers.IO) { SecureStore(context).load() }
                val key = cn.pocket.assistant.context.ConversationModelOptions.modelKey(connection.id, first.id)
                assertEquals("low", disk.conversationModelOptions[firstKey]?.get(key)?.effort)
                assertEquals("high", disk.conversationModelOptions[secondKey]?.get(key)?.effort)
                assertEquals(firstHistory, disk.sessions.getValue(firstKey))
                assertEquals(secondHistory, disk.sessions.getValue(secondKey))
                // Context is shared storage; legacy per-conversation snapshots are no longer authoritative.
                assertEquals(ContextOptions(16384, true, 75), ContextPreferences(context).get(connection.id, first.id, connection.platformId))
                assertEquals(otherModelDefaults, ContextPreferences(context).get(connection.id, "second-model", connection.platformId))
            }
        }
    }

    @Test fun immediateStopBeforeFirstIoReturnsReleasesTaskAndPersistsStop(): Unit = runBlocking {
        withFixture(Script()) { script, key ->
            // A single main-thread turn prevents the first IO completion from resuming
            // the task before cancellation, even when the emulator is fast.
            val job = withContext(Dispatchers.Main) {
                vm.draft = PROMPT
                vm.send()
                val started = requireNotNull(vm.runningTasks.single().job)
                vm.stop()
                started
            }
            withTimeout(15_000) { job.join() }
            assertTrue(job.isCancelled)
            val trace = withContext(Dispatchers.Main) {
                assertFalse(vm.busy)
                assertEquals(0, vm.runningTaskCount)
                assertFalse(vm.phoneControlBusy)
                vm.data.taskRuns.getValue(key).single()
            }
            assertEquals("stopped", trace.state)
            assertTrue(trace.steps.isEmpty())
            assertTrue(script.requests.isEmpty())
            val disk = awaitStoredTrace(key, trace)
            val turns = disk.sessions.getValue(key)
            assertEquals(PROMPT, turns.first().text)
            assertEquals(turns.lastIndex, trace.replyIndex)
            assertTrue(turns.last().text.startsWith("任务已停止"))
            awaitTaskNotification(false)
        }
    }

    @Test fun stoppingAWaitingPauseExitsWithoutDispatchingTheHeldToolBatch(): Unit = runBlocking {
        withFixture(Script()) { script, key ->
            withContext(Dispatchers.Main) { vm.draft = PROMPT; vm.send() }
            awaitLatch(script.firstEntered)
            withContext(Dispatchers.Main) { assertTrue(vm.busy); vm.togglePause() }
            script.firstRelease.countDown()
            eventually { vm.paused }
            assertPausedWithoutDispatch(script)
            withContext(Dispatchers.Main) { vm.stop() }
            eventually { !vm.busy && !vm.paused && !vm.pauseRequested }
            val run = withContext(Dispatchers.Main) { vm.data.taskRuns.getValue(key).single() }
            assertEquals("stopped", run.state)
            assertEquals(listOf("load-device"), run.steps.map { it.id })
            assertEquals(listOf("done"), run.steps.map { it.state })
            awaitStoredTrace(key, run)
            awaitTaskNotification(false)
            assertEquals(2, script.requests.size)
        }
    }

    @Test fun resumeSkipsOldCallsAndKeepsInternalNotesAndTraceWithTheOriginalReply(): Unit = runBlocking {
        withFixture(Script()) { script, key ->
            withContext(Dispatchers.Main) { vm.draft = PROMPT; vm.send() }
            awaitLatch(script.firstEntered)
            withContext(Dispatchers.Main) { vm.togglePause() }
            script.firstRelease.countDown()
            eventually { vm.paused }
            assertPausedWithoutDispatch(script)
            withContext(Dispatchers.Main) { vm.togglePause() }

            // The replacement request performs only a fresh get_device_info. Hold its final reply,
            // pause again and prove that the pre-pause final answer is discarded on resume.
            awaitLatch(script.finalEntered)
            withContext(Dispatchers.Main) {
                val steps = vm.data.taskRuns.getValue(key).single().steps
                assertEquals(listOf("done", "skipped", "skipped", "done"), steps.map { it.state })
                vm.togglePause()
            }
            script.finalRelease.countDown()
            eventually { vm.paused }
            assertEquals(4, script.requests.size)
            withContext(Dispatchers.Main) { vm.togglePause() }
            eventually { !vm.busy }

            val snapshot = withContext(Dispatchers.Main) { vm.data }
            val history = snapshot.sessions.getValue(key)
            val run = snapshot.taskRuns.getValue(key).single()
            assertEquals("complete", run.state)
            assertEquals(listOf("load-device", "stale-one", "stale-two", "fresh-read"), run.steps.map { it.id })
            assertEquals(listOf("done", "skipped", "skipped", "done"), run.steps.map { it.state })
            assertEquals(5, script.requests.size)
            assertEquals(listOf(PROMPT), history.filter { it.role == "user" && !it.internalNote }.map { it.text })
            assertTrue("Resume guidance must be a hidden internal note, not a fabricated user turn.", history.any { it.role == "user" && it.internalNote })
            assertFalse(history.any { it.role == "assistant" && it.text == "discard this pre-pause answer" })
            assertEquals(FINAL, history[requireNotNull(run.replyIndex)].text)
            assertEquals("assistant", history[run.replyIndex!!].role)
            val skippedResults = history.filter { it.role == "tool" && it.toolCallId in setOf("stale-one", "stale-two") }
            assertEquals(setOf("stale-one", "stale-two"), skippedResults.map { it.toolCallId }.toSet())
            assertEquals(2, skippedResults.size)
            assertTrue(skippedResults.all { JSONObject(it.text).getString("code") == "resume_requires_observation" })
            val observed = JSONObject(history.single { it.role == "tool" && it.toolCallId == "fresh-read" }.text)
            assertTrue(observed.getBoolean("ok"))
            assertTrue(observed.has("battery_percent"))
            val disk = awaitStoredTrace(key, run)
            assertEquals(history, disk.sessions.getValue(key))
            assertEquals(FINAL, disk.sessions.getValue(key)[run.replyIndex!!].text)
        }
    }

    @Test fun toolEnabledChatsInferInParallelAndStoppingOneKeepsTheOtherAndDrafts(): Unit = runBlocking {
        withFixture(ConcurrentScript()) { script, firstKey ->
            val firstTask = withContext(Dispatchers.Main) {
                vm.draft = "parallel-first"; vm.send(); vm.draft = "first unsent draft"
                vm.runningTasks.single().id
            }
            awaitLatch(script.entered("parallel-first"))
            val secondKey = withContext(Dispatchers.Main) {
                vm.newChat(); assertFalse(vm.busy); assertEquals("", vm.draft)
                vm.draft = "parallel-second"; vm.send(); vm.draft = "second unsent draft"
                requireNotNull(vm.data.activeConversationKey)
            }
            // This barrier cannot be reached if merely enabling phone tools serializes inference.
            awaitLatch(script.entered("parallel-second"))
            withContext(Dispatchers.Main) {
                assertEquals(2, vm.runningTaskCount)
                assertFalse(vm.phoneControlBusy); assertFalse(vm.device.taskActive)
                vm.stopTask(firstTask)
            }
            script.release("parallel-first")
            eventually { vm.runningTaskCount == 1 }
            withContext(Dispatchers.Main) {
                assertEquals(secondKey, vm.data.activeConversationKey); assertTrue(vm.busy)
                assertEquals("second unsent draft", vm.draft)
                assertTrue(vm.openConversation(firstKey)); assertFalse(vm.busy)
                assertEquals("first unsent draft", vm.draft)
                assertTrue(vm.openConversation(secondKey)); assertTrue(vm.busy)
                assertEquals("second unsent draft", vm.draft)
            }
            assertTrue(withContext(Dispatchers.IO) { taskNotificationVisible() })
            script.release("parallel-second")
            eventually { vm.runningTaskCount == 0 }
            val snapshot = withContext(Dispatchers.Main) { vm.data }
            assertEquals("stopped", snapshot.taskRuns.getValue(firstKey).single().state)
            assertEquals("complete", snapshot.taskRuns.getValue(secondKey).single().state)
            assertEquals("reply:parallel-second", snapshot.sessions.getValue(secondKey).last().text)
            assertFalse(snapshot.sessions.getValue(firstKey).any { it.text.contains("parallel-second") })
            awaitStoredTrace(secondKey, snapshot.taskRuns.getValue(secondKey).single())
        }
    }

    @Test fun cancellingQueuedControlDoesNotEndTheCurrentOwnersDeviceSession(): Unit = runBlocking {
        withFixture(ConcurrentScript(control = true)) { script, firstKey ->
            withContext(Dispatchers.Main) { vm.draft = "control-first"; vm.send() }
            awaitLatch(script.entered("control-first"))
            withContext(Dispatchers.Main) { assertTrue(vm.device.taskActive) }
            val secondTask = withContext(Dispatchers.Main) {
                vm.newChat(); vm.draft = "control-second"; vm.send()
                vm.runningTasks.single { it.conversationId != firstKey }
            }
            eventually { secondTask.state == "waiting_resource" }
            withContext(Dispatchers.Main) {
                assertEquals(2, vm.runningTaskCount); assertTrue(vm.device.taskActive)
                vm.stopTask(secondTask.id)
            }
            eventually { !secondTask.active }
            withContext(Dispatchers.Main) {
                assertTrue("Cancelling a waiter must not cancel the owner's executor.", vm.device.taskActive)
                assertEquals(1, vm.runningTaskCount)
                val waitingSteps = vm.data.taskRuns.getValue(secondTask.conversationId).single().steps
                assertEquals(listOf("load:control-second"), waitingSteps.map { it.id })
                assertEquals(listOf("done"), waitingSteps.map { it.state })
            }
            assertEquals(2, script.count("control-second"))
            script.release("control-first")
            eventually { vm.runningTaskCount == 0 }
            withContext(Dispatchers.Main) {
                assertFalse(vm.device.taskActive)
                assertEquals("complete", vm.data.taskRuns.getValue(firstKey).single().state)
                val ownerSteps = vm.data.taskRuns.getValue(firstKey).single().steps
                assertEquals(listOf(TaskToolGroups.NAME, "get_device_info"), ownerSteps.map { it.tool })
                assertEquals(listOf("done", "done"), ownerSteps.map { it.state })
            }
        }
    }

    @Test fun remoteReplyRunsBesideLocalChatWithoutChangingSelectionOrDraft(): Unit = runBlocking {
        withFixture(ConcurrentScript()) { script, localKey ->
            withContext(Dispatchers.Main) { vm.draft = "parallel-local"; vm.send(); vm.draft = "local draft stays here" }
            awaitLatch(script.entered("parallel-local"))
            val remote = async { vm.handleChannelMessage("feishu", "synthetic-bound-channel", "synthetic-sender", "parallel-remote", false) }
            awaitLatch(script.entered("parallel-remote"))
            withContext(Dispatchers.Main) {
                assertEquals(localKey, vm.data.activeConversationKey)
                assertEquals("local draft stays here", vm.draft)
                assertEquals(2, vm.runningTaskCount)
                assertTrue(vm.runningTasks.any { it.remoteOwner != null && it.conversationId != localKey })
            }
            script.release("parallel-remote")
            assertEquals("reply:parallel-remote", withTimeout(10_000) { remote.await() })
            withContext(Dispatchers.Main) {
                assertEquals(localKey, vm.data.activeConversationKey)
                assertEquals("local draft stays here", vm.draft); assertTrue(vm.busy)
            }
            script.release("parallel-local")
            eventually { vm.runningTaskCount == 0 }
            val snapshot = withContext(Dispatchers.Main) { vm.data }
            assertFalse(snapshot.sessions.getValue(localKey).any { it.text.contains("parallel-remote") })
        }
    }

    @Test fun delegatedAnalysisUsesThreeConcurrentWorkersAndAccountsToParentTask(): Unit = runBlocking {
        withFixture(TeamScript()) { script, key ->
            val parent = withContext(Dispatchers.Main) {
                vm.draft = "team-parent"; vm.send(); vm.runningTasks.single()
            }
            awaitLatch(script.workersEntered)
            withContext(Dispatchers.Main) {
                assertEquals(1, vm.runningTaskCount)
                assertFalse(vm.phoneControlBusy); assertFalse(vm.device.taskActive)
                val steps = vm.data.taskRuns.getValue(key).single().steps
                assertEquals(3, steps.count { it.tool == "agent_analysis" && it.state == "running" })
            }
            script.workersRelease.countDown()
            eventually { vm.runningTaskCount == 0 }
            val snapshot = withContext(Dispatchers.Main) { vm.data }
            val trace = snapshot.taskRuns.getValue(key).single()
            assertEquals("complete", trace.state)
            assertEquals("team-synthesis", snapshot.sessions.getValue(key)[requireNotNull(trace.replyIndex)].text)
            assertEquals(3, trace.steps.count { it.tool == "agent_analysis" && it.state == "done" })
            assertEquals(1, trace.steps.count { it.tool == "delegate_analysis" && it.state == "done" })
            assertEquals(5, script.requests.size)
            val workerRequests = script.requests.filter { it.getJSONArray("messages").getJSONObject(0).getString("content") == cn.pocket.assistant.tasks.AgentTeamTools.WORKER_PROMPT }
            assertEquals(3, workerRequests.size)
            assertTrue(workerRequests.all { !it.has("tools") || it.getJSONArray("tools").length() == 0 })
            val tracker = (field("usageTracker\$delegate").get(vm) as Lazy<*>).value
            val ledger = UsageTrackedRequest::class.java.getDeclaredField("ledger").apply { isAccessible = true }.get(tracker) as UsageLedger
            val usage = ledger.state.value.entries
            assertEquals(5, usage.size)
            assertEquals(3, usage.count { it.ticket.purpose == "agent_analysis" })
            assertTrue(usage.all { it.ticket.taskId == parent.id && it.ticket.conversationId == key && it.outcome == "completed" })
            awaitStoredTrace(key, trace)
        }
    }

    private suspend fun assertPausedWithoutDispatch(script: Script) {
        awaitTaskNotification(true)
        delay(200)
        withContext(Dispatchers.Main) {
            assertTrue(vm.busy); assertTrue(vm.paused); assertTrue(vm.pauseRequested)
            assertEquals("paused", vm.activeTaskTrace?.state)
            assertEquals(listOf("load-device"), vm.activeTaskTrace!!.steps.map { it.id })
            assertEquals(listOf("done"), vm.activeTaskTrace!!.steps.map { it.state })
            assertEquals(listOf("请求动作：${TaskToolGroups.NAME}"), vm.events.filter { it.startsWith("请求动作：") })
            assertFalse("Loading tools must not acquire the phone execution session.", vm.device.taskActive)
            assertFalse(vm.phoneControlBusy)
        }
        assertEquals(2, script.requests.size)
    }

    private suspend fun <S : FixtureScript> withFixture(script: S, test: suspend (S, String) -> Unit) {
        assumeTrue("Dedicated debug emulator only.", BuildConfig.DEBUG &&
            (Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk") || Build.MODEL.contains("Emulator")))
        assertTrue("The emulator harness must grant notification permission.", notifications.areNotificationsEnabled())
        // The application owns this VM. A foreground activity is required for TaskService,
        // but composing the chat screen would also observe and mutate our temporary fixture.
        // The debug-only activity keeps these VM tests separate from the previous UI scenario.
        ActivityScenario.launch(ComponentActivity::class.java).use {
            eventually { !vm.loading }
            withContext(Dispatchers.Main) {
                assumeTrue("Refuse to replace real model connections or user conversations.", vm.data.connections.isEmpty() &&
                    vm.data.sessions.values.flatten().none { it.text.isNotBlank() || it.attachments.isNotEmpty() })
                assumeTrue("Refuse to interrupt existing tasks, attachments or voice calls.", vm.runningTaskCount == 0 && !vm.connectionBusy && !vm.device.manualTestActive &&
                    !vm.importingAttachments && vm.pendingAttachments.isEmpty() && !VoiceState.active && !VoiceState.callActive)
            }
            // A preceding chat can finish before its foreground notification is removed.
            // Never credit that notification to the synthetic task we are about to start.
            awaitTaskNotification(false)
            val baseline = withContext(Dispatchers.Main) { vm.data }
            val oldDrafts = withContext(Dispatchers.Main) { delegate<Map<String?, String>>("drafts").value }
            val oldEfforts = withContext(Dispatchers.Main) { delegate<Map<String?, String>>("efforts").value }
            val oldMessages = withContext(Dispatchers.Main) { delegate<Map<String?, String>>("idleMessages").value }
            val oldEvents = withContext(Dispatchers.Main) { delegate<List<String>>("idleEvents").value }
            val oldTasks = withContext(Dispatchers.Main) { delegate<Map<String, TaskRuntime>>("taskRuntimes").value }
            val oldTools = withContext(Dispatchers.Main) { vm.toolsEnabled }
            val oldPreferenceTools = vm.preferences.toolsEnabled
            val oldSpeak = vm.preferences.speakResults
            // Save the original lazy providers without initializing production clients.
            val oldRelay = field("relay\$delegate").get(vm)
            val oldUsage = field("usageTracker\$delegate").get(vm)
            val cache = File(context.cacheDir, "pause-fixture-${UUID.randomUUID()}")
            check(cache.mkdirs())
            val client = OkHttpClient.Builder().addInterceptor(script).dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = throw IOException("Fixture attempted DNS; no network permitted.")
            }).build()
            val connection = Connection("pause-fixture-${UUID.randomUUID()}", "custom", "Synthetic pause fixture", "https://pause-fixture.invalid/v1/", "synthetic-key-only", Protocol.CHAT_COMPLETIONS)
            val route = ConversationRoute(connection.id, "pause-model", true)
            val key = SessionHistory.newKey(route)
            val fixture = StoredState(connections = listOf(SavedConnection(connection, listOf(ModelInfo("pause-model", "Synthetic model", 32768, "{\"tool_use\":true}")), "pause-model")),
                selectedConnection = connection.id, selectedModel = "pause-model", sessions = mapOf(key to emptyList()), activeConversationKey = key,
                conversationRoutes = mapOf(key to route), conversationContextStarts = mapOf(key to 0))
            var testFailure: Throwable? = null
            try {
                withContext(Dispatchers.Main) {
                    flushVm()
                    field("relay\$delegate").set(vm, lazyOf(RelayClient(client, false)))
                    field("usageTracker\$delegate").set(vm, lazyOf(UsageTrackedRequest(UsageLedger(File(cache, "usage.json")))))
                    delegate<StoredState>("data").value = fixture
                    vm.toolsEnabled = true; vm.preferences.toolsEnabled = true; vm.preferences.speakResults = false; vm.effort = "auto"
                    flushVm()
                }
                test(script, key)
            } catch (failure: Throwable) {
                testFailure = failure
                throw failure
            } finally {
                // Attempt every restoration step even if a test assertion, service wait or writer fails.
                // Keep the original test failure and attach any cleanup failures as suppressed errors.
                withContext(NonCancellable) {
                    var cleanupFailure: Throwable? = null
                    suspend fun cleanupStep(block: suspend () -> Unit) {
                        try { block() } catch (failure: Throwable) {
                            if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure!!.addSuppressed(failure)
                        }
                    }
                    script.releaseAll()
                    cleanupStep {
                        val jobs = withContext(Dispatchers.Main) {
                            val jobs = vm.runningTasks.mapNotNull { it.job }
                            vm.stopAll()
                            jobs
                        }
                        withTimeout(15_000) { jobs.forEach { it.join() } }
                        eventually { vm.runningTaskCount == 0 }
                    }
                    cleanupStep { awaitTaskNotification(false) }
                    // Drain task checkpoints before restoring, then persist the baseline with the same writer.
                    cleanupStep { withContext(Dispatchers.Main) { flushVm() } }
                    cleanupStep {
                        val modelIds = withContext(Dispatchers.Main) {
                            (vm.data.connections.firstOrNull { it.connection.id == connection.id }?.models.orEmpty().map { it.id } +
                                fixture.connections.single().models.map { it.id } + "").distinct()
                        }
                        // Only remove this UUID-scoped fixture's shared model/connection settings.
                        modelIds.forEach { ContextPreferences(context).clear(connection.id, it) }
                    }
                    cleanupStep {
                        withContext(Dispatchers.Main) {
                            delegate<StoredState>("data").value = baseline
                            delegate<Map<String?, String>>("drafts").value = oldDrafts
                            delegate<Map<String?, String>>("efforts").value = oldEfforts
                            delegate<Map<String?, String>>("idleMessages").value = oldMessages
                            delegate<Map<String, TaskRuntime>>("taskRuntimes").value = oldTasks
                            vm.toolsEnabled = oldTools
                            vm.preferences.toolsEnabled = oldPreferenceTools; vm.preferences.speakResults = oldSpeak
                            delegate<List<String>>("idleEvents").value = oldEvents
                            @Suppress("UNCHECKED_CAST")
                            (field("conversationContexts").get(vm) as MutableMap<String, *>).keys.retainAll(baseline.sessions.keys)
                        }
                    }
                    cleanupStep { withContext(Dispatchers.Main) { field("relay\$delegate").set(vm, oldRelay); field("usageTracker\$delegate").set(vm, oldUsage) } }
                    cleanupStep { withContext(Dispatchers.Main) { flushVm() } }
                    cleanupStep { client.dispatcher.executorService.shutdownNow(); client.connectionPool.evictAll() }
                    cleanupStep {
                        check(cache.canonicalFile.parentFile == context.cacheDir.canonicalFile)
                        check(cache.deleteRecursively()) { "Synthetic test cache could not be removed." }
                    }
                    cleanupFailure?.let { failure -> testFailure?.addSuppressed(failure) ?: throw failure }
                }
            }
        }
    }

    private fun field(name: String) = AssistantViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }
    @Suppress("UNCHECKED_CAST") private fun <T> delegate(name: String) = field("${name}\$delegate").get(vm) as MutableState<T>
    private suspend fun flushVm(): Unit = suspendCancellableCoroutine { continuation ->
        try {
            val method = AssistantViewModel::class.java.getDeclaredMethod("flushState", Continuation::class.java).apply { isAccessible = true }
            if (method.invoke(vm, continuation) !== COROUTINE_SUSPENDED && continuation.isActive) continuation.resume(Unit)
        } catch (e: InvocationTargetException) { if (continuation.isActive) continuation.resumeWithException(e.targetException) }
        catch (e: Exception) { if (continuation.isActive) continuation.resumeWithException(e) }
    }
    private suspend fun awaitLatch(latch: CountDownLatch) { assertTrue("Synthetic relay did not reach its expected barrier.", withContext(Dispatchers.IO) { latch.await(10, TimeUnit.SECONDS) }) }
    private suspend fun eventually(predicate: () -> Boolean) = withTimeout(15_000) {
        while (!withContext(Dispatchers.Main) { predicate() }) delay(25)
    }
    private fun taskNotificationVisible() =
        notifications.activeNotifications.any { it.notification.channelId == "pangdu_tasks" }
    private suspend fun awaitTaskNotification(visible: Boolean) = withTimeout(15_000) {
        // NotificationManager is a synchronous Binder call. Do not poll it on the UI thread.
        withContext(Dispatchers.IO) {
            while (taskNotificationVisible() != visible) delay(25)
        }
    }
    private suspend fun awaitStoredTrace(key: String, expected: TaskTrace): StoredState = withTimeout(10_000) {
        var current = withContext(Dispatchers.IO) { SecureStore(context).load() }
        while (current.taskRuns[key]?.singleOrNull() != expected) {
            delay(25)
            current = withContext(Dispatchers.IO) { SecureStore(context).load() }
        }
        current
    }

    private abstract class FixtureScript : Interceptor {
        abstract fun releaseAll()

        /** Exercise the production streaming decoder as well as non-streaming worker calls. */
        protected fun fixtureResponse(request: okhttp3.Request, body: JSONObject): Response {
            val payload = if (request.header("Accept") == "text/event-stream") {
                val choice = body.getJSONArray("choices").getJSONObject(0)
                val delta = choice.getJSONObject("message")
                delta.optJSONArray("tool_calls")?.let { tools ->
                    for (index in 0 until tools.length()) tools.getJSONObject(index).put("index", index)
                }
                fun event(choices: JSONArray) = JSONObject().put("id", body.getString("id"))
                    .put("model", body.getString("model")).put("choices", choices)
                val chunk = event(JSONArray().put(JSONObject().put("index", 0).put("delta", delta)))
                val stop = event(JSONArray().put(JSONObject().put("index", 0).put("delta", JSONObject())
                    .put("finish_reason", choice.getString("finish_reason"))))
                val usage = event(JSONArray()).put("usage", body.getJSONObject("usage"))
                "data: $chunk\n\ndata: $stop\n\ndata: $usage\n\ndata: [DONE]\n\n"
                    .toResponseBody("text/event-stream; charset=utf-8".toMediaType())
            } else body.toString().toResponseBody("application/json".toMediaType())
            return Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).code(200)
                .message("Synthetic fixture").body(payload).build()
        }
    }

    private class TeamScript : FixtureScript() {
        val requests = CopyOnWriteArrayList<JSONObject>()
        val workersEntered = CountDownLatch(3)
        val workersRelease = CountDownLatch(1)
        override fun releaseAll() { workersRelease.countDown() }
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            check(request.url.host == "pause-fixture.invalid" && request.url.encodedPath == "/v1/chat/completions")
            check(request.header("Authorization") == "Bearer synthetic-key-only")
            val buffer = Buffer(); requireNotNull(request.body).writeTo(buffer)
            val payload = JSONObject(buffer.readUtf8()).also(requests::add)
            val messages = payload.getJSONArray("messages")
            val worker = messages.getJSONObject(0).optString("content") == cn.pocket.assistant.tasks.AgentTeamTools.WORKER_PROMPT
            val message = when {
                worker -> {
                    workersEntered.countDown()
                    check(workersRelease.await(15, TimeUnit.SECONDS))
                    JSONObject().put("role", "assistant").put("content", "analysis-result:" + messages.getJSONObject(1).getString("content"))
                }
                (0 until messages.length()).any { messages.getJSONObject(it).optString("role") == "tool" } ->
                    JSONObject().put("role", "assistant").put("content", "team-synthesis")
                else -> {
                    val tasks = JSONArray((1..3).map { JSONObject().put("title", "worker-$it").put("prompt", "analysis-$it") })
                    JSONObject().put("role", "assistant").put("content", "").put("tool_calls", JSONArray().put(
                        JSONObject().put("id", "delegate-fixture").put("type", "function").put("function",
                            JSONObject().put("name", "delegate_analysis").put("arguments", JSONObject().put("tasks", tasks).toString()))))
                }
            }
            val body = JSONObject().put("id", UUID.randomUUID().toString()).put("model", "pause-model")
                .put("choices", JSONArray().put(JSONObject().put("message", message).put("finish_reason", if (message.has("tool_calls")) "tool_calls" else "stop")))
                .put("usage", JSONObject().put("prompt_tokens", 20).put("completion_tokens", 10).put("total_tokens", 30))
            return fixtureResponse(request, body)
        }
    }

    private class ConcurrentScript(private val control: Boolean = false) : FixtureScript() {
        private val entered = ConcurrentHashMap<String, CountDownLatch>()
        private val releases = ConcurrentHashMap<String, CountDownLatch>()
        private val counts = ConcurrentHashMap<String, AtomicInteger>()
        fun entered(prompt: String): CountDownLatch = entered.computeIfAbsent(prompt) { CountDownLatch(1) }
        fun release(prompt: String) { releases.computeIfAbsent(prompt) { CountDownLatch(1) }.countDown() }
        fun count(prompt: String) = counts[prompt]?.get() ?: 0
        override fun releaseAll() { releases.values.forEach { it.countDown() } }
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            check(request.url.host == "pause-fixture.invalid" && request.url.encodedPath == "/v1/chat/completions")
            check(request.header("Authorization") == "Bearer synthetic-key-only")
            val buffer = Buffer(); requireNotNull(request.body).writeTo(buffer)
            val payload = JSONObject(buffer.readUtf8())
            val messages = payload.getJSONArray("messages")
            val prompt = (0 until messages.length()).map { messages.getJSONObject(it) }
                .first { it.optString("role") == "user" }.getString("content")
            val ordinal = counts.computeIfAbsent(prompt) { AtomicInteger() }.incrementAndGet()
            val message = if (control && ordinal == 1) {
                assertToolRegistered(payload, TaskToolGroups.NAME)
                assertToolAbsent(payload, "get_device_info")
                loadDeviceGroup("load:$prompt")
            } else if (control && ordinal == 2) {
                assertToolRegistered(payload, "get_device_info")
                assertSuccessfulToolResult(messages, "load:$prompt")
                JSONObject().put("role", "assistant").put("content", "").put("tool_calls", JSONArray().put(
                    JSONObject().put("id", "read:$prompt").put("type", "function").put("function",
                        JSONObject().put("name", "get_device_info").put("arguments", "{}"))))
            } else {
                if (control) assertSuccessfulToolResult(messages, "read:$prompt")
                val release = releases.computeIfAbsent(prompt) { CountDownLatch(1) }
                entered(prompt).countDown()
                check(release.await(15, TimeUnit.SECONDS)) { "Synthetic request barrier timed out: $prompt" }
                JSONObject().put("role", "assistant").put("content", "reply:$prompt")
            }
            val body = JSONObject().put("id", "synthetic:$prompt:$ordinal").put("model", "pause-model")
                .put("choices", JSONArray().put(JSONObject().put("message", message).put("finish_reason", if (message.has("tool_calls")) "tool_calls" else "stop")))
                .put("usage", JSONObject().put("prompt_tokens", 20).put("completion_tokens", 10).put("total_tokens", 30))
            return fixtureResponse(request, body)
        }
    }

    private class Script : FixtureScript() {
        val requests = CopyOnWriteArrayList<JSONObject>()
        val firstEntered = CountDownLatch(1); val firstRelease = CountDownLatch(1)
        val finalEntered = CountDownLatch(1); val finalRelease = CountDownLatch(1)
        private val count = AtomicInteger()
        override fun releaseAll() { firstRelease.countDown(); finalRelease.countDown() }
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            check(request.url.host == "pause-fixture.invalid" && request.url.encodedPath == "/v1/chat/completions")
            check(request.header("Authorization") == "Bearer synthetic-key-only")
            val buffer = Buffer(); requireNotNull(request.body).writeTo(buffer)
            val payload = JSONObject(buffer.readUtf8()).also(requests::add)
            val ordinal = count.incrementAndGet()
            val message = when (ordinal) {
                1 -> {
                    assertToolRegistered(payload, TaskToolGroups.NAME)
                    assertToolAbsent(payload, "get_device_info")
                    loadDeviceGroup("load-device")
                }
                2 -> {
                    assertToolRegistered(payload, "get_device_info")
                    assertSuccessfulToolResult(payload.getJSONArray("messages"), "load-device")
                    firstEntered.countDown(); check(firstRelease.await(12, TimeUnit.SECONDS)); calls("stale-one", "stale-two")
                }
                3 -> { assertToolRegistered(payload, "get_device_info"); calls("fresh-read") }
                4 -> {
                    assertSuccessfulToolResult(payload.getJSONArray("messages"), "fresh-read")
                    finalEntered.countDown(); check(finalRelease.await(12, TimeUnit.SECONDS))
                    JSONObject().put("role", "assistant").put("content", "discard this pre-pause answer")
                }
                5 -> JSONObject().put("role", "assistant").put("content", FINAL)
                else -> throw IOException("Unexpected extra model request: $ordinal")
            }
            val body = JSONObject().put("id", "synthetic-$ordinal").put("model", "pause-model")
                .put("choices", JSONArray().put(JSONObject().put("message", message).put("finish_reason", if (message.has("tool_calls")) "tool_calls" else "stop")))
                .put("usage", JSONObject().put("prompt_tokens", 20).put("completion_tokens", 10).put("total_tokens", 30))
            return fixtureResponse(request, body)
        }
        private fun calls(vararg ids: String): JSONObject = JSONObject().put("role", "assistant").put("content", "")
            .put("tool_calls", JSONArray(ids.map { JSONObject().put("id", it).put("type", "function")
                .put("function", JSONObject().put("name", "get_device_info").put("arguments", "{}")) }))
    }
    companion object {
        private fun loadDeviceGroup(id: String): JSONObject = JSONObject().put("role", "assistant").put("content", "")
            .put("tool_calls", JSONArray().put(JSONObject().put("id", id).put("type", "function").put("function",
                JSONObject().put("name", TaskToolGroups.NAME).put("arguments", JSONObject().put("group", "device").toString()))))
        private fun assertToolRegistered(payload: JSONObject, name: String) {
            val tools = payload.getJSONArray("tools")
            check((0 until tools.length()).any { tools.getJSONObject(it).getJSONObject("function").getString("name") == name }) {
                "Synthetic model attempted an unregistered tool: $name"
            }
        }
        private fun assertToolAbsent(payload: JSONObject, name: String) {
            val tools = payload.optJSONArray("tools") ?: return
            check((0 until tools.length()).none { tools.getJSONObject(it).getJSONObject("function").getString("name") == name }) {
                "Device tools must be loaded on demand: $name"
            }
        }
        private fun assertSuccessfulToolResult(messages: JSONArray, id: String) {
            val result = (0 until messages.length()).map { messages.getJSONObject(it) }
                .single { it.optString("role") == "tool" && it.optString("tool_call_id") == id }
            check(JSONObject(result.getString("content")).getBoolean("ok")) { "Synthetic tool failed: $id" }
        }
        private const val PROMPT = "读取设备信息，测试暂停恢复；不要改变手机设置。"
        private const val FINAL = "设备信息已读取，合成暂停恢复验证结束。"
    }
}
