package cn.pocket.assistant.pc

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import java.io.IOException
import java.io.InputStream
import java.util.UUID

private data class Selection(val name: String, val size: Long) {
    fun legacy() = TransferOffer(name, Math.toIntExact(size))
}

private data class Destination(val tree: Uri, val label: String)

private fun directory(tree: Uri): Uri {
    require(tree.scheme == "content" && DocumentsContract.isTreeUri(tree))
    return DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
}

// A provider may change a suggested name or expose no display name. Never display a raw content URI.
private fun displayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }?.takeIf { name -> name.isNotBlank() && name.length <= 255 &&
        name.none { it.isISOControl() || it.category == CharCategory.FORMAT || it == '\u2028' || it == '\u2029' } }
}.getOrNull()

private fun metadata(context: Context, uri: Uri): Selection {
    require(uri.scheme == "content")
    val fields = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    return requireNotNull(context.contentResolver.query(uri, fields, null, null, null)).use {
        require(it.moveToFirst())
        val sizeColumn = it.getColumnIndexOrThrow(OpenableColumns.SIZE)
        require(!it.isNull(sizeColumn))
        val size = it.getLong(sizeColumn)
        require(size in 0..ResumableOffer.MAX)
        val name = requireNotNull(it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
        ResumableOffer.validateName(name)
        Selection(name, size)
    }
}

private class UnconfirmedOutput : IOException()

private fun createReceived(context: Context, tree: Uri, offer: Selection, source: InputStream, sha256: String,
                           active: () -> Boolean): String {
    val resolver = context.contentResolver
    val parent = directory(tree)
    check(active())
    // Only write to a newly created document. Never use the offered name as a path.
    val prefix = UUID.randomUUID().toString().take(12) + "-"
    val name = receivedName(prefix, offer.name)
    val created = checkNotNull(DocumentsContract.createDocument(resolver, parent, "application/octet-stream", name))
    // A provider that redirects creation to an old document must never cause a write or deletion.
    if (created.scheme != "content" || created.authority != parent.authority ||
        !DocumentsContract.isTreeUri(created) ||
        DocumentsContract.getTreeDocumentId(created) != DocumentsContract.getTreeDocumentId(parent) ||
        DocumentsContract.getDocumentId(created) == DocumentsContract.getDocumentId(parent))
        throw UnconfirmedOutput()
    val actual = displayName(context, created)?.takeIf { it.startsWith(prefix) } ?: throw UnconfirmedOutput()
    try {
        check(active())
        checkNotNull(resolver.openOutputStream(created, "w")).use { target ->
            val buffer = ByteArray(32768)
            var pos = 0L
            while (pos < offer.size) {
                check(active())
                val count = source.read(buffer, 0, minOf(offer.size - pos, buffer.size.toLong()).toInt())
                check(count > 0)
                check(active())
                target.write(buffer, 0, count)
                pos += count
            }
            check(source.read() == -1)
            target.flush()
        }
        check(active())
        // The destination can be a cloud or removable provider. Verify the closed document before SAVED.
        val written = checkNotNull(resolver.openInputStream(created)).use {
            ResumableTransfer.hash(it, offer.size, active)
        }
        if (written != sha256) throw IOException("保存后校验失败")
    } catch (e: Exception) {
        if (!runCatching { DocumentsContract.deleteDocument(resolver, created) }.getOrDefault(false))
            throw UnconfirmedOutput()
        throw e
    }
    return actual
}

private enum class Phase { HASH, CONNECT, REQUEST, WAIT_PC, CHECK_PART, TRANSFER, SAVE }
private enum class Stop { PAUSE, USER, BACKGROUND, TIMEOUT, DECLINED, NO_CONSENT }

internal class ConfirmedUpload(val owner: Computer, val uri: Uri, val offer: ResumableOffer)

private data class Notice(
    val title: String, val detail: String, val completed: Boolean = false, val resume: Boolean = false
)

private class FileAttempt(
    val source: Pair<Uri, Selection>?,
    val destination: Destination?,
    val legacy: Boolean,
    val retry: TransferReminder?
) {
    val meter = FileTransferMeter()
    var file by mutableStateOf(source?.second)
    var phase by mutableStateOf(Phase.CONNECT)
    var consent by mutableStateOf<CompletableDeferred<Boolean>?>(null)
    var stopped by mutableStateOf<Stop?>(null)
    var job: Job? = null
    val session = PcTerminal()
    @Volatile var savedAs: String? = null
    @Volatile var receipt = false
    @Volatile var checkpoint: String? = null
    @Volatile private var uploaded: ResumableOffer? = null

    fun stop(reason: Stop) {
        if (stopped != null || receipt) return
        stopped = reason
        consent?.complete(false)
        consent = null
        job?.cancel()
        Thread({ session.close() }, "PangduFileClose").start()
    }

    private suspend fun approve(item: Selection): Boolean {
        file = item
        val decision = CompletableDeferred<Boolean>()
        consent = decision
        val approved = withTimeoutOrNull(180_000L) { decision.await() }
        consent = null
        if (approved != true) stopped = if (approved == null) Stop.NO_CONSENT else Stop.DECLINED
        return approved == true
    }

    suspend fun transfer(context: Context, pc: Computer, secret: ByteArray?, staging: ReceiveStaging) {
        val running = currentCoroutineContext().job
        val active = { running.isActive && session.connected }
        fun openSelected(): InputStream {
            val entry = checkNotNull(source)
            require(metadata(context, entry.first) == entry.second)
            return checkNotNull(context.contentResolver.openInputStream(entry.first))
        }
        fun save(stream: InputStream, digest: String) {
            phase = Phase.SAVE
            savedAs = createReceived(context, checkNotNull(destination).tree, checkNotNull(file), stream, digest) {
                active() && session.transferOpen
            }
        }

        // Hash before starting the computer's approval window.
        val prepared = if (source != null && !legacy) {
            phase = Phase.HASH
            withContext(Dispatchers.IO) {
                val digest = openSelected().use { stream ->
                    ResumableTransfer.hash(stream, source.second.size) { running.isActive }
                }
                ResumableOffer(source.second.name, source.second.size, digest).also { offer ->
                    retry?.checkOffer(pc, true, source.first.toString(), offer)
                    checkpoint = TransferReminder.key(pc, source.first.toString(), offer, true)
                }
            }
        } else null
        phase = Phase.CONNECT
        val channel = withContext(Dispatchers.IO) {
            val proof = PairingKey.get(pc.id, false)
            PhoneLoginChoice.connect(session, context, pc, secret,
                if (!pc.isTunnel && secret == null) PhoneKey.get(pc.id) else null, proof = proof)
            val stream = session.fileTransfer().buffered()
            PairingKey.exchangeFile(session, pc, proof, stream)
            stream
        }
        // Windows enables its picker only after receiving the first offer or request.
        phase = Phase.REQUEST
        fun writeFrame(frame: String) {
            session.write(frame)
            if (phase == Phase.REQUEST) phase = Phase.WAIT_PC
        }
        val update: (Int) -> Unit = { if (it == 100) receipt = true }
        if (legacy) {
            val wire = TransferWire(channel, ::writeFrame, session::writeFileBlock, active, update)
            wire.onPosition = {
                if (it == 0L) phase = Phase.TRANSFER
                meter.record(it)
            }
            if (source != null) withContext(Dispatchers.IO) {
                openSelected().use { wire.send(source.second.legacy(), it) }
            } else {
                val offer = withContext(Dispatchers.IO) { wire.request() }
                if (!approve(Selection(offer.name, offer.size.toLong()))) return
                phase = Phase.TRANSFER
                withContext(Dispatchers.IO) {
                    wire.receive(offer) { bytes ->
                        val digest = bytes.inputStream().use { ResumableTransfer.hash(it, bytes.size.toLong(), active) }
                        bytes.inputStream().use { save(it, digest) }
                    }
                }
            }
        } else {
            val wire = ResumableTransfer(channel, ::writeFrame, session::writeFileBlock, active, update)
            wire.onPosition = meter::record
            if (prepared != null) withContext(Dispatchers.IO) {
                staging.send(pc, checkNotNull(source).first.toString(), prepared, wire, retry) {
                    phase = Phase.CHECK_PART
                    openSelected()
                }
                // V2 send returns only after the complete source and the peer's SAVED digest match.
                uploaded = prepared
            } else {
                val tree = checkNotNull(destination).tree
                val offer = withContext(Dispatchers.IO) {
                    wire.request().also {
                        retry?.checkOffer(pc, false, tree.toString(), it)
                        checkpoint = TransferReminder.key(pc, tree.toString(), it, false)
                    }
                }
                if (!approve(Selection(offer.name, offer.size))) return
                phase = Phase.CHECK_PART
                withContext(Dispatchers.IO) {
                    val onPhone = tree.authority == "com.android.externalstorage.documents" &&
                        DocumentsContract.getTreeDocumentId(tree).startsWith("primary:")
                    staging.receive(pc, tree.toString(), offer, wire, retry, onPhone) { file ->
                        file.inputStream().use { save(it, offer.sha256) }
                    }
                }
            }
        }
    }

    fun result(pc: Computer, error: Exception?, onUpload: ((ConfirmedUpload) -> Unit)?): Notice {
        val item = file
        val progress = meter.sample()
        val saved = savedAs
        val where = "已保存到 ${destination?.label} · $saved"
        if (receipt && item != null) {
            val detail = if (saved != null) "$where\n${transferSize(item.size)} · 已发出保存回执"
                else "${item.name} · ${transferSize(item.size)}\n${pc.name} 已确认保存"
            val offer = uploaded
            if (onUpload != null && !legacy && source != null && offer != null && stopped == null && error == null) {
                val problem = VerifiedUploadText.problem(offer)
                if (problem == null) onUpload(ConfirmedUpload(pc, source.first, offer))
                return Notice("传输完成 · SHA-256 校验通过", if (problem == null) detail else "$detail\n$problem",
                    completed = true)
            }
            return Notice("传输完成 · SHA-256 校验通过", detail, completed = true)
        }
        if (saved != null) return Notice("手机已保存，回执未确认", "$where\n请先核对文件，避免重复接收。")
        if (stopped == Stop.DECLINED) return Notice("已拒绝接收", "本次没有保存文件。")
        if (stopped == Stop.NO_CONSENT) return Notice("接收确认超时", "请重新打开电脑端「文件互传」，再次请求文件。")
        if (stopped == null && error is PairingRejected) {
            if (error.reason == PairingRejected.Reason.NO_RESPONSE)
                return Notice("电脑端文件互传未响应", "请先在电脑打开「文件互传」并保持窗口开启，再从手机重试。仍无响应时，请在「连接检查」中核对手机助手。")
            return Notice("配对校验未通过", error.hint)
        }
        if (error is IdentityReview) return Notice("电脑身份发生变化", "已停止传输。请在电脑「连接检查」中核对 SSH 指纹和地址，不一致时不要继续。")
        if (error is TransferMismatchException) return Notice("与上次文件不符",
            "已停止续传，原进度保留。请核对原文件、名称和接收目录。")
        if (error is TransferResumeUnavailable) return Notice("未找到匹配的续传位置",
            "请先核对电脑和手机的接收目录。确认没有保存后，可重新选择并发起新传输。")
        if (error is TransferSpaceException) return Notice("手机空间不足",
            "还需腾出约 ${transferSize(error.missing)}，再重试。手机内置目录需同时容纳暂存和最终文件。")
        if (error is UnconfirmedOutput) return Notice("未能确认手机保存结果",
            "未发送保存回执。请检查所选目录是否留有文件，再决定是否重试。")
        if (error is TransferIntegrityException) return Notice("SHA-256 校验未通过",
            if (source == null) "文件未写入接收目录。请确认电脑文件没有改动后重试。"
            else "手机文件在传输期间发生变化，请核对电脑接收目录后重新选择文件。")
        if (source != null && progress != null && progress.position == item?.size)
            return Notice("未收到电脑保存回执", "请先在电脑接收目录核对「${item.name}」，避免重复发送。")
        val canResume = !legacy && progress != null && progress.position > 0
        val reason = when (stopped) {
            Stop.PAUSE -> "已暂停传输"
            Stop.USER -> "已停止传输"
            Stop.BACKGROUND -> "已转入后台，传输已停止"
            Stop.TIMEOUT -> "传输超时"
            else -> when {
                phase == Phase.SAVE -> "手机保存失败"
                phase == Phase.HASH -> "无法校验手机文件"
                phase == Phase.CONNECT -> "未能连接电脑"
                progress == null -> "未能开始传输"
                else -> "传输未完成"
            }
        }
        val detail = when {
            stopped == null && phase == Phase.HASH -> "请确认文件可读、内容未改变，再重新选择。"
            stopped == null && phase == Phase.CONNECT && error != null -> pcError(error)
            stopped == null && phase == Phase.SAVE -> "请检查目录权限、剩余空间和连接，核对目录后再试。"
            canResume -> "电脑重新打开「文件互传」，选择原文件和目录。两端核对一致后续传。"
            legacy -> "兼容模式无法续传，请核对接收目录后重新传输。"
            else -> "请在电脑重新打开「文件互传」并及时确认。旧版电脑可开启兼容模式。"
        }
        return Notice(reason, detail, resume = canResume && stopped != Stop.USER)
    }
}

@Composable
internal fun FileTransferPanel(pc: Computer, useKey: Boolean, password: String, clearPassword: () -> Unit) {
    FileTransferPanel(pc, useKey, password, inline = false, clearPassword = clearPassword)
}

@Composable
internal fun FileTransferPanel(
    pc: Computer, useKey: Boolean, password: String, inline: Boolean,
    uploadSession: ComputerSession? = null, onMaterial: ((String, String) -> Unit)? = null, clearPassword: () -> Unit
) {
    key(pc.id, pc.user, pc.port, pc.fingerprint, pc.pairedPhone) {
        TransferControls(pc, useKey, password, inline, clearPassword, uploadSession = uploadSession, onMaterial = onMaterial)
    }
}

@Composable
private fun TransferControls(
    pc: Computer, useKey: Boolean, password: String, inline: Boolean, clearPassword: () -> Unit,
    terminal: TerminalFilesState? = null, contentModifier: Modifier = Modifier,
    uploadSession: ComputerSession? = null, onMaterial: ((String, String) -> Unit)? = null,
    credentials: (@Composable () -> Unit)? = null
) {
    var expanded by remember { mutableStateOf(false) }
    var legacy by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var local by remember { mutableStateOf<Pair<Uri, Selection>?>(null) }
    var folder by remember { mutableStateOf<Destination?>(null) }
    var current by remember { mutableStateOf<FileAttempt?>(null) }
    var note by remember { mutableStateOf<Notice?>(null) }
    var pending by remember { mutableStateOf(emptyList<TransferReminder>()) }
    var pickingFor by remember { mutableStateOf<TransferReminder?>(null) }
    var retry by remember { mutableStateOf<TransferReminder?>(null) }
    val receipts = uploadSession?.takeIf { inline && terminal == null && onMaterial != null }
    val attempt = current
    val busy = attempt != null || reading
    if (!inline) {
        OutlinedButton({ expanded = !expanded }, Modifier.fillMaxWidth(), enabled = !busy) {
            Text(if (expanded) "收起文件互传" else "文件互传")
        }
        if (!expanded) return
    }
    if (pc.pairedPhone.isBlank()) {
        Text("请先在电脑上选择「配对手机」，再用胖嘟扫码配对。", Modifier.testTag("file-unpaired"),
            style = MaterialTheme.typography.bodyMedium)
        return
    }

    val owner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val staging = remember(context) { ReceiveStaging(context.applicationContext.noBackupFilesDir) }
    suspend fun refresh() {
        pending = withContext(Dispatchers.IO) {
            runCatching { staging.pending(pc) }.getOrDefault(emptyList())
        }
    }
    LaunchedEffect(staging) { refresh() }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) current?.stop(Stop.BACKGROUND)
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            current?.stop(Stop.BACKGROUND)
        }
    }

    fun select(uri: Uri?, sending: Boolean) {
        val requested = pickingFor
        pickingFor = null
        if (uri == null) return
        if (current != null || reading) return
        folder = null
        local = null
        note = null
        retry = null
        reading = true
        scope.launch {
            try {
                if (requested != null && !requested.selected(pc, sending, uri.toString()))
                    throw TransferMismatchException()
                if (sending) {
                    val item = withContext(Dispatchers.IO) { metadata(context, uri) }
                    if (requested != null && requested.total != item.size) throw TransferMismatchException()
                    local = uri to item
                } else {
                    folder = withContext(Dispatchers.IO) {
                        Destination(uri, displayName(context, directory(uri)) ?: "所选目录")
                    }
                }
                retry = requested
            } catch (e: CancellationException) {
                throw e
            } catch (_: TransferMismatchException) {
                note = Notice(if (sending) "请重选上次的文件" else "请重选上次的目录",
                    "所选项与续传记录不符。未连接电脑，原进度保留。")
            } catch (_: Exception) {
                note = if (sending) Notice("无法读取文件", "请选择名称有效、大小明确且不超过 8 GiB 的文件。")
                    else Notice("无法读取目录", "请重新选择手机上的接收目录。")
            } finally {
                reading = false
            }
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        select(it, true)
    }
    val target = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        select(it, false)
    }
    fun choose(sending: Boolean, entry: TransferReminder? = null) {
        // Invalidate the old receipt immediately, even while the system picker is open.
        receipts?.discardUpload()
        pickingFor = entry
        if (entry != null) legacy = false
        runCatching {
            if (sending) pick.launch(arrayOf("*/*")) else target.launch(null)
        }.onFailure {
            pickingFor = null
            note = Notice("未找到文件选择器", "请检查系统文件管理器是否可用。")
        }
    }
    fun discard(entry: TransferReminder) {
        if (current != null || reading) return
        receipts?.discardUpload()
        reading = true
        scope.launch {
            try {
                val removed = withContext(Dispatchers.IO) { runCatching { staging.discard(pc, entry) }.getOrDefault(false) }
                if (retry == entry) {
                    local = null
                    folder = null
                    retry = null
                }
                note = when {
                    !removed -> Notice("未完成清理", "进度可能已变化或正在使用，请核对最新记录。")
                    entry.sending -> Notice("已移除发送提示", "电脑上的传输进度保留。")
                    else -> Notice("已清理手机暂存", "已保存的文件不受影响。")
                }
                refresh()
            } finally {
                reading = false
            }
        }
    }
    val tooLarge = legacy && (local?.second?.size ?: 0L) > TransferOffer.MAX
    val loggedIn = pc.isTunnel || useKey || password.isNotEmpty()
    fun start() {
        if (current != null || reading || !loggedIn || tooLarge || (local == null) == (folder == null)) return
        receipts?.discardUpload()
        focusManager.clearFocus()
        val run = FileAttempt(local, folder, legacy, retry)
        val secret = if (pc.isTunnel || useKey) null else password.toByteArray()
        clearPassword()
        current = run
        note = null
        run.job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val deadline = launch {
                delay(if (run.legacy) 180_000L else 2L * 60 * 60 * 1000)
                run.stop(Stop.TIMEOUT)
            }
            var failure: Exception? = null
            try {
                run.transfer(context, pc, secret, staging)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e
            } finally {
                deadline.cancel()
                secret?.fill(0)
                withContext(NonCancellable) {
                    withContext(Dispatchers.IO) { run.session.close() }
                    refresh()
                }
                // A stop can race with final IO. Prefer a proven save/receipt to a generic cancellation.
                note = run.result(pc, failure, if (receipts != null && isActive) receipts::keepUpload else null)
                retry = pending.firstOrNull { it.id == (run.checkpoint ?: run.retry?.id) }
                if (run.receipt || run.savedAs != null || run.stopped == Stop.USER ||
                    failure is TransferMismatchException || failure is TransferResumeUnavailable ||
                    failure is UnconfirmedOutput || (retry?.sending == true && retry?.position == retry?.total)) {
                    local = null
                    folder = null
                    retry = null
                }
                current = null
            }
        }
    }

    // The session and activity-result launchers live above the visibility check. Returning to
    // the shell must not dispose the transfer or bypass a later receive approval.
    if (terminal != null) {
        TerminalTransferStatus(terminal, attempt, note)
        if (!terminal.open) {
            if (attempt != null) ReceiveApproval(attempt, pc)
            return
        }
    }
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Column(contentModifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (reading) {
            Text("正在读取所选项…", style = type.bodyMedium)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else if (attempt != null) {
            ActiveTransfer(attempt, pc)
        } else {
            val upload = receipts?.uploadFor(pc)
            val restored = upload?.let {
                Notice("传输完成 · SHA-256 校验通过",
                    "${it.offer.name} · ${transferSize(it.offer.size)}\n${pc.name} 已确认保存", completed = true)
            }
            (restored ?: note)?.let { result ->
                Surface(Modifier.fillMaxWidth().testTag("file-result").semantics { liveRegion = LiveRegionMode.Polite },
                    shape = MaterialTheme.shapes.small, color = colors.surfaceVariant) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(result.title, style = type.titleSmall, color = if (result.completed || result.resume)
                            colors.primary else colors.onSurface)
                        SelectionContainer { Text(result.detail, style = type.bodyMedium) }
                        if (upload != null && onMaterial != null) {
                            key(upload) {
                                UploadMaterialAction(upload, invalid = { hint ->
                                    if (receipts.uploadFor(pc) === upload) {
                                        receipts.discardUpload()
                                        note = result.copy(detail = "${result.detail}\n$hint")
                                    }
                                }) { name, text ->
                                    if (receipts.uploadFor(pc) === upload && current == null && !reading) {
                                        receipts.discardUpload()
                                        onMaterial(name, text)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            credentials?.invoke()
            if (retry == null) PendingTransfers(pending, { choose(it.sending, it) }, ::discard)
            Text("请在电脑打开「文件互传」", style = type.titleMedium)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FileChoice("选文件发送", "手机 → 电脑", Icons.Outlined.UploadFile, local != null,
                    Modifier.weight(1f).testTag("file-send")) {
                    choose(true)
                }
                FileChoice("选目录接收", "电脑 → 手机", Icons.Outlined.FolderOpen, folder != null,
                    Modifier.weight(1f).testTag("file-receive")) {
                    choose(false)
                }
            }
            local?.second?.let { Text("${it.name} · ${transferSize(it.size)}", style = type.bodyMedium) }
            folder?.let { Text("接收目录 · ${it.label}\n新文件名会添加随机前缀，保留原文件。", style = type.bodyMedium) }
            retry?.let { entry ->
                Text("已选原${if (entry.sending) "文件" else "目录"} · 上次进度 ${transferSize(entry.position)}\n" +
                    "连接时将核对完整文件摘要和断点。电脑也需选择原${if (entry.sending) "目录" else "文件"}。",
                    style = type.bodyMedium, color = colors.primary)
                TextButton({ local = null; folder = null; retry = null; note = null }) { Text("返回待核对列表") }
            }
            if (local != null || folder != null) {
                if (tooLarge) Text("文件超过 16 MiB，请关闭兼容模式并使用新版电脑端。", color = colors.error, style = type.bodyMedium)
                if (!loggedIn) Text("请先在上方填写本次 Windows 登录密码。", color = colors.primary, style = type.bodyMedium)
                Button(::start, Modifier.fillMaxWidth().testTag("file-start"), enabled = loggedIn && !tooLarge) {
                    Text(when {
                        retry != null -> "核对并续传"
                        local != null -> "确认发送到 " + pc.name
                        else -> "向电脑请求文件"
                    })
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("兼容旧版电脑", style = type.bodyMedium)
                    Text(if (legacy) "单文件 16 MiB · 3 分钟内完成 · 不支持续传"
                        else "单文件最高 8 GiB · 支持断点续传", style = type.bodySmall, color = colors.onSurfaceVariant)
                }
                Switch(legacy, {
                    receipts?.discardUpload()
                    legacy = it
                    if (note?.resume == true) note = null
                },
                    Modifier.testTag("file-legacy").semantics { contentDescription = "兼容旧版电脑" },
                    enabled = retry == null)
            }
            Text("传输时请保持此页在前台，锁屏或离开会中断。", style = type.bodySmall, color = colors.onSurfaceVariant)
        }
        Text("手机编号 " + pc.pairedPhone.take(12), style = type.bodySmall, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun UploadMaterialAction(upload: ConfirmedUpload, invalid: (String) -> Unit, onMaterial: (String, String) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val deliver by rememberUpdatedState(onMaterial)
    var checking by remember { mutableStateOf<Job?>(null) }
    val reject by rememberUpdatedState(invalid)
    fun cancel() {
        checking?.cancel()
        checking = null
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) cancel() }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            cancel()
        }
    }
    Text("将已核验的文字放入草稿，确认后才发给电脑 AI", style = MaterialTheme.typography.bodySmall)
    if (checking != null) {
        TextButton(onClick = ::cancel) { Text("正在核对原文件 · 取消") }
        return
    }
    FilledTonalButton(onClick = {
        if (checking != null || !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@FilledTonalButton
        val operation = scope.launch(start = CoroutineStart.LAZY) {
            val request = currentCoroutineContext().job
            try {
                val text = try {
                    runInterruptible(Dispatchers.IO) {
                        val offer = upload.offer
                        request.ensureActive()
                        if (metadata(context, upload.uri) != Selection(offer.name, offer.size))
                            throw VerifiedUploadText.Rejected(VerifiedUploadText.CHANGED)
                        request.ensureActive()
                        checkNotNull(context.contentResolver.openInputStream(upload.uri)).use { stream ->
                            VerifiedUploadText.read(offer, stream) { request.ensureActive() }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (checking === request && isActive) reject((error as? VerifiedUploadText.Rejected)?.hint
                        ?: "无法重新读取手机上的原文件，请确认文件仍可访问后重新上传。")
                    return@launch
                }
                ensureActive()
                if (checking === request && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
                    deliver(upload.offer.name, text)
            } finally {
                if (checking === request) checking = null
            }
        }
        checking = operation
        operation.start()
    }, modifier = Modifier.fillMaxWidth().testTag("file-use-material")) {
        Text("用这份文件提问")
    }
}

@Composable
private fun FileChoice(
    title: String, direction: String, icon: ImageVector, selected: Boolean, modifier: Modifier, pick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = pick, modifier = modifier.semantics { role = Role.Button; this.selected = selected },
        shape = MaterialTheme.shapes.medium,
        color = if (selected) colors.primaryContainer else colors.surface,
        border = BorderStroke(1.dp, if (selected) colors.primary else colors.outlineVariant)) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Icon(icon, contentDescription = null, tint = colors.primary)
            Text(title, style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
            Text(direction, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun ActiveTransfer(attempt: FileAttempt, pc: Computer) {
    val item = attempt.file
    val sending = attempt.source != null
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val stopped = attempt.stopped != null
    val decision = attempt.consent
    var progress by remember(attempt) { mutableStateOf(attempt.meter.sample()) }
    LaunchedEffect(attempt) {
        while (isActive) {
            progress = attempt.meter.sample()
            delay(250)
        }
    }
    val data = progress
    val status = when {
        stopped -> "正在停止传输…"
        decision != null -> "等待手机确认接收"
        attempt.phase == Phase.SAVE -> "校验通过，正在保存到手机…"
        data != null && data.position == item?.size -> if (sending) "等待电脑校验和保存回执…" else "正在校验文件…"
        data != null -> if (sending) "正在发送" else "正在接收"
        attempt.phase == Phase.HASH -> "正在校验手机文件…"
        attempt.phase == Phase.CONNECT -> "正在连接并核对配对信息…"
        attempt.phase == Phase.CHECK_PART -> "正在校验可续传的部分…"
        attempt.phase == Phase.REQUEST -> "正在发送文件请求…"
        attempt.phase == Phase.WAIT_PC -> if (sending) "请在电脑点「选择保存目录」并确认" else "请在电脑点「选择电脑文件」并确认"
        else -> if (sending) "正在发送" else "正在接收"
    }
    Text(if (sending) "手机 → ${pc.name}" else "${pc.name} → 手机", style = type.labelLarge, color = colors.primary)
    item?.let { Text(it.name, style = type.titleMedium) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(status, Modifier.weight(1f), style = type.bodyMedium)
        if (data != null && item != null && item.size > 0)
            Text("${data.percent(item.size)}%", style = type.titleMedium, color = colors.primary)
    }
    val bar = Modifier.fillMaxWidth().testTag("file-progress")
    if (data != null && item != null && item.size > 0) {
        LinearProgressIndicator(progress = { data.percent(item.size) / 100f }, modifier = bar)
        val speed = if (data.position == item.size || stopped) "" else
            data.bytesPerSecond?.let { " · ${transferSize(it)}/s" } ?: " · 计算速率中"
        Text("${transferSize(data.position)} / ${transferSize(item.size)}$speed", style = type.bodyMedium)
        if (data.offset > 0L) Text("已校验续传起点 · ${transferSize(data.offset)}",
            style = type.bodySmall, color = colors.primary)
    } else {
        LinearProgressIndicator(modifier = bar)
        if (item != null) Text(transferSize(item.size), style = type.bodySmall)
    }
    if (decision == null) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!attempt.legacy && data != null && item != null && data.position in 1 until item.size) {
                FilledTonalButton({ attempt.stop(Stop.PAUSE) }, Modifier.weight(1f).testTag("file-pause"),
                    enabled = !stopped) { Text("暂停传输") }
            }
            OutlinedButton({ attempt.stop(Stop.USER) }, Modifier.weight(1f).testTag("file-stop"),
                enabled = !stopped) { Text("停止传输") }
        }
        Text("请保持此页在前台，锁屏或离开会中断。", style = type.bodySmall, color = colors.onSurfaceVariant)
    } else ReceiveApproval(attempt, pc)
}

@Composable
private fun ReceiveApproval(attempt: FileAttempt, pc: Computer) {
    val item = attempt.file ?: return
    val decision = attempt.consent ?: return
    val type = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    AlertDialog(onDismissRequest = { attempt.stop(Stop.DECLINED) }, title = { Text("接收电脑文件？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(pc.name, style = type.labelLarge, color = colors.primary)
                Text(item.name, style = type.titleMedium)
                Text("${transferSize(item.size)} · ${item.size} 字节")
                Text("接收目录 · ${attempt.destination?.label}\n文件名添加随机前缀。保存后会读回校验，不会自动打开。" +
                    if (attempt.legacy) "" else "中断后手机将保留 24 小时私有暂存，可手动清理。")
            }
        },
        confirmButton = { TextButton({ decision.complete(true) }) { Text("接收") } },
        dismissButton = { TextButton({ attempt.stop(Stop.DECLINED) }) { Text("拒绝") } })
}

/** Does not contain credentials or a terminal transport. Owned by the current connected screen. */
@Stable
internal class TerminalFilesState {
    var open by mutableStateOf(false)
        private set
    var running by mutableStateOf(false)
        internal set
    var label by mutableStateOf("文件")
        internal set

    var visited by mutableStateOf(false)
        private set
    fun toggle() {
        visited = true
        open = !open
    }
}

internal fun Computer.supportsTerminalFiles(): Boolean =
    pairedPhone.isNotBlank() && (isTunnel || user.isNotBlank()) && fingerprint.isNotBlank() &&
        runCatching { checked() }.isSuccess

@Composable
private fun TerminalTransferStatus(state: TerminalFilesState, attempt: FileAttempt?, note: Notice?) {
    var progress by remember(attempt) { mutableStateOf<FileTransferProgress?>(null) }
    // The expanded panel owns its own meter. Poll only while the terminal is visible.
    LaunchedEffect(attempt, state.open) {
        if (attempt != null && !state.open) while (isActive) {
            progress = attempt.meter.sample()
            delay(250)
        }
    }
    val total = attempt?.file?.size ?: 0L
    val label = when {
        attempt == null -> when {
            note == null -> "文件"
            note.completed -> "已完成"
            note.resume -> "待续传"
            else -> "查结果"
        }
        attempt.stopped != null -> "停止中"
        attempt.consent != null -> "待接收"
        attempt.phase == Phase.SAVE -> "保存中"
        attempt.phase == Phase.HASH -> "校验中"
        attempt.phase == Phase.CONNECT -> "连接中"
        attempt.phase == Phase.WAIT_PC -> "等电脑确认"
        progress != null && total > 0L -> (if (attempt.source != null) "发 " else "收 ") +
            progress!!.percent(total) + "%"
        else -> "传输中"
    }
    SideEffect {
        state.running = attempt != null
        state.label = label
    }
}

@Composable
internal fun ColumnScope.TerminalFiles(
    pc: Computer, hasKey: Boolean, preferKey: Boolean, state: TerminalFilesState
) {
    if (!state.visited || !pc.supportsTerminalFiles()) return
    key(pc.id, pc.user, pc.port, pc.fingerprint, pc.pairedPhone) {
        // A second, independently authenticated SSH connection. Never read the terminal draft,
        // never keep a login password when returning to the terminal or when changing identity.
        var useKey by remember(hasKey, preferKey) { mutableStateOf(hasKey && preferKey) }
        var password by remember(state.open, useKey) { mutableStateOf("") }
        val scroll = rememberScrollState()
        LaunchedEffect(state.running, state.label.takeIf { !state.running }) {
            if (state.running || state.label != "文件") scroll.scrollTo(0)
        }
        TransferControls(pc, useKey, password, inline = true, clearPassword = { password = "" },
            terminal = state, contentModifier = Modifier.weight(1f).verticalScroll(scroll).padding(bottom = 18.dp)) {
            if (pc.isTunnel) {
                Text("使用免配置加密连接传输，无需输入密码。切换槽位或锁屏会中断。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text("文件单独登录，回到终端仍可传输。切换槽位或锁屏会中断。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (hasKey) Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(useKey, { useKey = it }, Modifier.testTag("terminal-file-key")
                        .semantics { contentDescription = "使用手机密钥传文件" })
                    Text("  使用手机密钥")
                }
                if (!useKey) OutlinedTextField(password, { password = it },
                    Modifier.fillMaxWidth().testTag("terminal-file-password"), singleLine = true,
                    label = { Text("文件传输密码 · 仅本次使用") },
                    visualTransformation = PasswordVisualTransformation())
            }
        }
    }
}
