package cn.pocket.assistant

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.ImageDecoder
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import cn.pocket.assistant.pc.*
import cn.pocket.assistant.ui.PocketTheme
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.*

internal fun openComputer(
    context:Context,
    autoScan:Boolean = false,
    selectPcId:String? = null,
    launchMode:String? = null,
    sessionId:String? = null
) =
    context.startActivity(Intent(context,ComputerActivity::class.java).apply {
        addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (autoScan) putExtra("auto_scan", true)
        if (!selectPcId.isNullOrBlank()) putExtra("select_pc_id", selectPcId)
        if (!launchMode.isNullOrBlank()) putExtra("launch_mode", launchMode)
        if (!sessionId.isNullOrBlank()) putExtra("session_id", sessionId)
    })

internal fun openNativeP2pViewer(
    context: Context,
    pcId: String = "",
    pcName: String = "",
    targetId: String = "",
    password: String = "",
    lanIp: String = "",
    meshIp: String = ""
) {
    val cached = if (pcId.isNotBlank()) PcDirectBridge.cachedNativeEndpoint(context, pcId) else ("" to "")
    val resolvedId = targetId.filter(Char::isDigit).ifBlank { cached.first }
    val resolvedPw = password.ifBlank { cached.second }
    val resolvedMesh = meshIp.trim().ifBlank { if (pcId.isNotBlank()) PcDirectBridge.cachedMeshIp(context, pcId) else "" }
    val primaryNode = RelayPoolStore.load(context).activePrimary()
    // Clean-room PangduStream v1 native MediaCodec 60FPS viewer (zero Flutter / zero AGPL!)
    if (BuildConfig.OPEN_SOURCE_MODE || !BuildConfig.NATIVE_VIEWER) {
        fun mapStreamEndpoint(raw: String, legacyPort: String, streamPort: Int): String {
            val s = raw.trim()
            if (s.isBlank()) return ""
            val host = s.substringBeforeLast(':', s)
            val port = s.substringAfterLast(':', "")
            return if (port == legacyPort || port == "21116" || port == "21117" || port.isBlank()) "$host:$streamPort" else s
        }
        val streamSignal = mapStreamEndpoint(primaryNode.idServer, "32116", cn.pocket.assistant.stream.PangduStreamProtocol.DEFAULT_SIGNAL_PORT)
        val streamRelay = mapStreamEndpoint(primaryNode.relayServer, "32117", cn.pocket.assistant.stream.PangduStreamProtocol.DEFAULT_RELAY_PORT)
        val savedPc = PcDirectBridge.loadAllComputers(context).firstOrNull { it.id == pcId }
        val streamDeviceCode = savedPc?.let { DeviceCode.of(it) }.orEmpty().ifBlank { resolvedId }
        val streamIntent = cn.pocket.assistant.stream.PangduStreamActivity.createIntent(
            context = context,
            pcId = pcId,
            targetName = pcName,
            deviceCode = streamDeviceCode,
            targetPassword = resolvedPw,
            targetLanIp = lanIp,
            targetMeshIp = resolvedMesh,
            streamPort = cn.pocket.assistant.stream.PangduStreamProtocol.DEFAULT_STREAM_PORT,
            signalServer = streamSignal,
            relayServer = streamRelay,
            autoConnect = resolvedPw.isNotBlank() && (streamDeviceCode.length in 6..10 || lanIp.isNotBlank() || resolvedMesh.isNotBlank())
        )
        runCatching { context.startActivity(streamIntent) }.onFailure { openComputer(context) }
        return
    }
    val intent = Intent().setClassName(context, context.packageName + ".NativeViewerActivity").apply {
        if (pcId.isNotBlank()) putExtra("pc_id", pcId)
        if (pcName.isNotBlank()) putExtra("target_name", pcName)
        if (resolvedId.isNotBlank()) putExtra("target_id", resolvedId)
        if (resolvedPw.isNotBlank()) putExtra("target_password", resolvedPw)
        if (lanIp.isNotBlank()) putExtra("target_lan_ip", lanIp)
        if (resolvedMesh.isNotBlank()) putExtra("target_mesh_ip", resolvedMesh)
        putExtra("server_id", primaryNode.idServer)
        putExtra("relay_server", primaryNode.relayServer)
        putExtra("server_key", primaryNode.publicKey)
        if (resolvedId.length in 6..10 || lanIp.isNotBlank() || resolvedMesh.isNotBlank()) putExtra("auto_connect", true)
    }
    runCatching { context.startActivity(intent) }.onFailure {
        openComputer(context)
    }
}

/**
 * Pins a 1-tap Android Home Screen shortcut that launches straight into full-screen 60FPS remote desktop for [pcName].
 */
internal fun pinRemoteDesktopShortcut(context: Context, pcId: String, pcName: String) {
    if (pcId.isBlank()) return
    val sm = context.getSystemService(ShortcutManager::class.java)
    if (sm == null || !sm.isRequestPinShortcutSupported) {
        Toast.makeText(context, "当前手机桌面不支持添加快捷图标（可在系统设置开启「创建桌面快捷方式」权限）", Toast.LENGTH_LONG).show()
        return
    }
    val launchIntent = Intent(context, MainActivity::class.java).apply {
        action = Intent.ACTION_VIEW
        putExtra("shortcut_remote_pc_id", pcId)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }
    val label = "远控 ${pcName.ifBlank { "电脑" }}".take(16)
    val info = ShortcutInfo.Builder(context, "pangdu_pc_${pcId.take(24)}")
        .setShortLabel(label)
        .setLongLabel("一键 60FPS 远控 ${pcName.ifBlank { "电脑" }}")
        .setIcon(Icon.createWithResource(context, R.mipmap.ic_launcher))
        .setIntent(launchIntent)
        .build()
    runCatching {
        if (sm.requestPinShortcut(info, null)) {
            Toast.makeText(context, "已请求添加「$label」到手机桌面", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(context, "添加桌面图标未成功，请检查系统桌面快捷方式权限", Toast.LENGTH_SHORT).show()
        }
    }.onFailure {
        Toast.makeText(context, "添加桌面图标失败：${it.message}", Toast.LENGTH_SHORT).show()
    }
}

/**
 * Single unified 1-tap 60FPS launcher used across the entire Android app (DeviceHub, Chat bar, ComputerActivity).
 * Automatically resolves and caches the PC's 9-digit 60FPS ID + unified password + LAN IPv4 direct shortcut.
 */
internal fun launchUnifiedRemoteDesktop(
    context: Context,
    scope: CoroutineScope,
    pc: Computer,
    hintNativeId: String = "",
    onLoadingChanged: (Boolean) -> Unit = {}
) {
    val cleanHint = hintNativeId.filter(Char::isDigit).takeIf { it.length in 6..10 }.orEmpty()
    val deviceCodeFallback = DeviceCode.of(pc).orEmpty()
    val cached = PcDirectBridge.cachedNativeEndpoint(context, pc.id)
    val lanIp = pc.host.trim()
    val cachedMesh = PcDirectBridge.cachedMeshIp(context, pc.id, pc)
    val cachedTargetId = if (!BuildConfig.NATIVE_VIEWER) deviceCodeFallback.ifBlank { cached.first } else cached.first
    if (cachedTargetId.length in 6..10 && cached.second.isNotBlank()) {
        openNativeP2pViewer(context, pcId = pc.id, pcName = pc.name, targetId = cachedTargetId, password = cached.second, lanIp = lanIp, meshIp = cachedMesh)
        return
    }
    onLoadingChanged(true)
    scope.launch {
        val ws = withTimeoutOrNull(3_200L) {
            runCatching { PcDirectBridge.ensureConnectedAndFetchWorkspace(context, pc) }.getOrNull()
        }
        onLoadingChanged(false)
        val finalTargetId = if (!BuildConfig.NATIVE_VIEWER) {
            deviceCodeFallback.ifBlank { ws?.nativeP2pId?.takeIf { it.length in 6..10 } ?: cached.first.ifBlank { cleanHint } }
        } else {
            ws?.nativeP2pId?.takeIf { it.length in 6..10 } ?: cached.first.ifBlank { cleanHint }
        }
        openNativeP2pViewer(
            context = context,
            pcId = pc.id,
            pcName = pc.name,
            targetId = finalTargetId,
            password = ws?.nativeP2pPassword?.takeIf { it.isNotBlank() } ?: cached.second,
            lanIp = ws?.lanIp?.takeIf { it.isNotBlank() } ?: lanIp,
            meshIp = ws?.meshIp?.takeIf { it.isNotBlank() } ?: cachedMesh
        )
    }
}

class ComputerActivity:ComponentActivity() {
    private lateinit var session:ComputerSession
    private lateinit var secondary:ComputerSession
    private lateinit var approvals:Map<Int,AgentApprovalNotices>
    private var activeSlot by mutableIntStateOf(1)
    private var launchScanNonce by mutableIntStateOf(0)
    private var directLaunchMode by mutableStateOf<String?>(null)
    private var directLaunchPcId by mutableStateOf<String?>(null)
    private var directLaunchSessionId by mutableStateOf<String?>(null)

    internal fun sessionFor(slot:Int):ComputerSession = when(slot) {
        1 -> session
        2 -> secondary
        else -> error("电脑智能体槽位无效")
    }

    private fun showSlot(slot:Int) {
        if(slot==activeSlot)return
        val next=sessionFor(slot)
        val previous=sessionFor(activeSlot)
        previous.leaveProjectReview()
        if(previous.desktop || previous.viewing)previous.disconnect()
        // Pick the same computer on first use, never copy credentials or connect automatically.
        if(next.selected==null && previous.selected!=null) next.select(previous.selected)
        activeSlot=slot
    }

    private fun reviewIntent(value:Intent?):Boolean {
        val slot=AgentApprovalNotices.intentSlot(value) ?: return true
        if(approvals[slot]?.handle(value)!=true)return false
        showSlot(slot)
        // The one-shot review must not run again if the Activity is recreated.
        setIntent(Intent(this,ComputerActivity::class.java))
        return true
    }

    private fun handleLaunchExtras(value:Intent?) {
        if (value == null) return
        val selectId = value.getStringExtra("select_pc_id")
        if (!selectId.isNullOrBlank()) {
            session.computers.firstOrNull { it.id == selectId }?.let { session.select(it) }
            directLaunchPcId = selectId
            value.removeExtra("select_pc_id")
        }
        val mode = value.getStringExtra("launch_mode")
        if (!mode.isNullOrBlank()) {
            directLaunchMode = mode
            value.removeExtra("launch_mode")
        }
        val sid = value.getStringExtra("session_id")
        if (!sid.isNullOrBlank()) {
            directLaunchSessionId = sid
            value.removeExtra("session_id")
        }
        if (value.getBooleanExtra("auto_scan", false)) {
            value.removeExtra("auto_scan")
            launchScanNonce++
        }
    }

    override fun onNewIntent(intent:Intent) {
        super.onNewIntent(intent)
        reviewIntent(intent)
        handleLaunchExtras(intent)
    }
    override fun onSaveInstanceState(outState:Bundle) {
        outState.putInt("pc-active-slot",activeSlot)
        super.onSaveInstanceState(outState)
    }
    override fun onStop(){
        if(!isChangingConfigurations && ::secondary.isInitialized) {
            for(vm in listOf(session,secondary)) {
                vm.leaveProjectReview()
                if(isFinishing && (vm.desktop || vm.viewing)) vm.disconnect()
            }
        }
        super.onStop()
    }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        // Screenshot restriction removed so user can freely capture PC screens and chats.
        session=ViewModelProvider(this)[ComputerSession::class.java]
        secondary=ViewModelProvider(this,object:ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T:ViewModel> create(modelClass:Class<T>):T {
                check(modelClass==ComputerSession::class.java)
                return ComputerSession(application,2) as T
            }
        })["pc-slot-2",ComputerSession::class.java]
        session.linkSlots(secondary)
        activeSlot=if(savedInstanceState?.getInt("pc-active-slot")==2)2 else 1
        approvals=listOf(session,secondary).associate { it.slot to AgentApprovalNotices(this,it) }
        if(!reviewIntent(intent)){finish();return}
        handleLaunchExtras(intent)
        approvals.values.forEach { it.bind() }
        setContent { PocketTheme(dark=isSystemInDarkTheme()) {
            val mode = directLaunchMode
            val targetPc = (directLaunchPcId?.let { id -> session.computers.firstOrNull { it.id == id } }
                ?: session.selected
                ?: session.computers.firstOrNull { it.isTunnel && it.pairedPhone.isNotBlank() })
            if (mode == "agent_terminal" && targetPc != null) {
                AgentTerminalScreen(
                    pc = targetPc,
                    initialSessionId = directLaunchSessionId.orEmpty(),
                    onClose = { directLaunchMode = null; directLaunchSessionId = null; finish() }
                )
            } else if (mode == "mapped_terminal" && targetPc != null) {
                val bind = PcDirectBridge.bindingFor(null, targetPc.id)
                MappedTerminalScreen(
                    pc = targetPc,
                    initialAgent = if (bind.agentId == "auto") "powershell" else bind.agentId,
                    initialCwd = bind.cwd,
                    initialPermission = bind.agentPermission,
                    onExit = { directLaunchMode = null; finish() }
                )
            } else {
                // Dispose password and voice input UI on a switch. Each ViewModel keeps its own live ACP.
                key(activeSlot) {
                    val launchScope = rememberCoroutineScope()
                    ComputerPage(
                        vm = sessionFor(activeSlot),
                        other = sessionFor(3-activeSlot),
                        showSlot = ::showSlot,
                        finish = ::finish,
                        autoScanNonce = launchScanNonce,
                        onOpenFastDesktop = { pc -> launchUnifiedRemoteDesktop(this@ComputerActivity, launchScope, pc) },
                        onOpenMappedTerminal = { pc -> directLaunchPcId = pc.id; directLaunchMode = "mapped_terminal" }
                    )
                }
            }
        } }
    }
}

internal fun readPcCode(c:Context,uri:Uri):Computer = readPcInvitation(c,uri).computer
private fun readPcInvitation(c:Context,uri:Uri):PcInvite {
    val src=ImageDecoder.createSource(c.contentResolver,uri)
    val bitmap=ImageDecoder.decodeBitmap(src){decoder,info,_->
        val size=info.size
        require(size.width.toLong()*size.height<=64000000)
        decoder.setTargetSampleSize(((maxOf(size.width,size.height)+1999)/2000).coerceAtLeast(1))
        decoder.allocator=ImageDecoder.ALLOCATOR_SOFTWARE
    }
    try{
        val w=bitmap.width;val h=bitmap.height
        val pixels=IntArray(w*h)
        bitmap.getPixels(pixels,0,w,0,0,w,h)
        val binary=BinaryBitmap(HybridBinarizer(RGBLuminanceSource(w,h,pixels)))
        val result=QRCodeReader().decode(binary,mapOf(DecodeHintType.TRY_HARDER to true,DecodeHintType.CHARACTER_SET to "UTF-8"))
        return PcInvite.parse(result.text)
    }finally{bitmap.recycle()}
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun ComputerPage(
    vm:ComputerSession,
    other:ComputerSession,
    showSlot:(Int)->Unit,
    finish:()->Unit,
    autoScanNonce:Int=0,
    onOpenFastDesktop:(Computer)->Unit = {},
    onOpenMappedTerminal:(Computer)->Unit = {}
) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val pc=vm.selected
    val terminalFiles = if (vm.slot == 1 && vm.ready && vm.connected && !vm.starting &&
        !vm.viewing && !vm.desktop && vm.mode == null && pc?.supportsTerminalFiles() == true) {
        remember(pc.id, pc.user, pc.port, pc.fingerprint, pc.pairedPhone) { TerminalFilesState() }
    } else null
    var pendingSlot by remember(terminalFiles) { mutableStateOf<Int?>(null) }
    var inbox by remember{mutableStateOf(PcRequests.pending())}
    LaunchedEffect(Unit) {
        while(isActive){inbox=PcRequests.pending();delay(3000)}
    }
    val ownInbox=inbox.filter { it.slot==vm.slot }
    val form=remember(pc?.id,pc?.user,vm.visitSelection) {
        vm.loginForm(pc?.let{current->ownInbox.firstOrNull{it.matches(current)}?.agent})
    }
    var edit by remember{mutableStateOf<Computer?>(null)}
    var invite by remember{mutableStateOf<PcInvite?>(null)}
    var pairingGuide by rememberSaveable { mutableStateOf(false) }
    var confirmRemove by remember{mutableStateOf(false)}
    var leaving by remember{mutableStateOf(false)}
    var help by remember{mutableStateOf(false)}
    var desktopMode by rememberSaveable{mutableStateOf(false)}
    var desktopFromLogin by rememberSaveable{mutableStateOf(false)}
    fun chooseDesktop(){
        vm.discardMaterial()
        desktopFromLogin=pc!=null
        desktopMode=true
        vm.status=""
    }
    fun handleScannedInvite(data:PcInvite?, pairingOnly:Boolean) {
        if (pairingOnly!=pairingGuide || edit!=null || vm.selected!=null || help || invite!=null) return
        if(data==null)vm.status=if(pairingOnly)"未识别到免配置配对码，请对准电脑上新生成的二维码。" else "未识别到胖嘟电脑码，请对准二维码或选择手动添加"
        else if(pairingOnly && data.code.isBlank())vm.status="这是普通连接码。请在电脑点「免配置扫码配对」生成配对码。"
        else {
            vm.status=""
            val scanned=data.computer
            val target=Computer.reviewScan(scanned,vm.computers)
            when {
                target==null -> vm.status="有多个相同账号的记录，请从已保存的电脑中选择并核对"
                vm.computers.size>=100 && vm.computers.none{it.id==target.id} -> vm.status="最多保存 100 台电脑"
                data.code.isNotBlank() -> invite=PcInvite(target,data.code)
                else -> edit=target
            }
        }
    }
    fun decode(uri:Uri){
        val pairingOnly=pairingGuide
        scope.launch{
            val data=withContext(Dispatchers.IO){
                runCatching{readPcInvitation(context,uri)}.getOrNull()
            }
            handleScannedInvite(data, pairingOnly)
        }
    }
    val gallery=rememberLauncherForActivityResult(ActivityResultContracts.GetContent()){uri->uri?.let{decode(it)}}
    fun pickImage(){
        vm.status=""
        runCatching{gallery.launch("image/*")}.onFailure{vm.status="未找到图片选择器"}
    }
    val liveScanner=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()){result->
        val data=result.data
        if(result.resultCode==android.app.Activity.RESULT_OK && data!=null){
            if(data.getBooleanExtra(QrScannerActivity.EXTRA_PICK_GALLERY,false)){
                pickImage()
            } else {
                val raw=data.getStringExtra(QrScannerActivity.EXTRA_QR_TEXT).orEmpty()
                if(raw.isNotBlank()){
                    val parsed=runCatching{PcInvite.parse(raw)}.getOrNull()
                    handleScannedInvite(parsed, pairingGuide)
                }
            }
        }
    }
    fun launchScanner(){
        runCatching{
            val subtitle=if(pairingGuide)"对准电脑「免配置扫码配对」里的二维码（自动识别，无需拍照）"
                else "对准 Windows 胖嘟连接助手上的二维码（自动识别，无需拍照）"
            liveScanner.launch(QrScannerActivity.intent(context, subtitle))
        }.onFailure{vm.status="无法打开扫码界面，可从相册导入电脑码"}
    }
    val grant=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){if(it)launchScanner() else vm.status="未启用相机，可从相册导入或手动添加"}
    fun scan(){
        vm.status=""
        if(context.checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED)launchScanner()
        else grant.launch(Manifest.permission.CAMERA)
    }
    LaunchedEffect(autoScanNonce) {
        if (autoScanNonce > 0 && pc == null && edit == null && invite == null) {
            scan()
        }
    }
    fun back(){
        when{
            invite!=null->{ invite=null;vm.status="" }
            edit!=null->{ edit=null;vm.status="" }
            help->help=false
            pairingGuide->{ pairingGuide=false;vm.status="" }
            vm.desktop->vm.disconnect()
            terminalFiles?.open == true -> terminalFiles.toggle()
            vm.connected||vm.starting->finish()
            desktopMode && (desktopFromLogin || pc==null)->{
                desktopMode=false
                desktopFromLogin=false
                vm.status=""
            }
            pc!=null->vm.select(null)
            other.connected || other.starting -> showSlot(other.slot)
            else->finish()
        }
    }
    BackHandler(onBack=::back)
    Scaffold(topBar={TopAppBar(
        title={ Text(when{
            edit!=null->"确认电脑信息"
            invite!=null->"配对手机"
            help->"连接指南"
            pairingGuide->"配对手机"
            desktopMode&&!vm.connected&&!vm.starting->"远程桌面"
            else->pc?.name?:"我的电脑"
        },maxLines=1) },
        navigationIcon={ IconButton(onClick=::back){Icon(Icons.AutoMirrored.Outlined.ArrowBack,"返回")} },
        actions={
            if (terminalFiles != null) {
                FilledTonalButton(
                    onClick = { terminalFiles.toggle() },
                    modifier = Modifier.padding(end = 10.dp).testTag("pc-terminal-files"),
                    enabled = !leaving
                ) { Text(if (terminalFiles.open) "回到终端" else terminalFiles.label) }
            }
            if (!help && edit == null && pc != null && vm.connected && vm.mode != null)
                AgentHistoryMenu(vm, pc.id)
            if(!help&&edit==null&&invite==null&&!vm.connected&&!vm.starting)TextButton({help=true}){Text("连接指南")}
        }
    )}){ padding->
        Column(Modifier.fillMaxSize().padding(padding).imePadding().padding(horizontal=18.dp)){
            if(!desktopMode && !vm.desktop && !vm.viewing && !help && edit==null && invite==null &&
                !pairingGuide && (vm.slot==2 || pc!=null || other.selected!=null || inbox.isNotEmpty())) {
                ComputerSlotBar(vm,other,inbox) { slot ->
                    if (terminalFiles?.running == true) pendingSlot = slot else showSlot(slot)
                }
            }
            if(vm.connected||vm.starting) SessionConsole(vm, leaving, terminalFiles, { leaving=true }) { showSlot(other.slot) }
            else if (edit != null) {
                val target = requireNotNull(edit)
                key(target.id) {
                    PcEditor(target, vm.computers.any { it.id == target.id }) {
                        vm.remember(it)
                        edit = null
                    }
                }
            } else key(pc?.id,desktopMode,help,edit?.id,invite!=null,pairingGuide) {
              Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)){
                if(vm.status.isNotBlank()) Text(vm.status,color=MaterialTheme.colorScheme.primary)
                when{
                    invite!=null->PairPhonePanel(requireNotNull(invite),{invite=null}) { paired, keyPrint ->
                        vm.remember(paired)
                        invite=null
                        pairingGuide=false
                        vm.status=if(keyPrint.isEmpty()) "已配对 · 连接时会核对双方身份"
                        else "已配对。请在电脑单独核对 SSH 手机公钥指纹，确认授权后再用密钥登录。未授权请关闭「使用手机密钥」。\n$keyPrint"
                    }
                    help->DirectHelp()
                    pairingGuide->PhonePairingGuide(::scan,::pickImage)
                    pc==null->{
                        if(vm.slot==1) ComputerBanner(desktopMode)
                        else Text("请选择电脑，在电脑端开启第二个托管智能体。切换槽位会保留当前连接。",style=MaterialTheme.typography.bodyMedium)
                        if(!desktopMode)ownInbox.groupBy{it.pcId}.forEach{(id,items)->
                            vm.computers.find{it.id==id}?.let{target->
                                OutlinedButton({vm.select(target)},Modifier.fillMaxWidth()){
                                    Text(target.name+" · 槽 "+vm.slot+" · "+items.size+" 项聊天任务待确认")
                                }
                            }
                        }
                        val nearby by remember { LanBeaconDiscovery.observeNearbyPcs() }.collectAsState(initial = emptyList())
                        Surface(
                            modifier = Modifier.fillMaxWidth().testTag("pc-nearby-panel"),
                            shape = RoundedCornerShape(18.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow
                        ) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        if (nearby.isEmpty()) "正在自动搜索附近电脑（同 Wi-Fi / 热点）" else "附近在线电脑（${nearby.size}）",
                                        style = MaterialTheme.typography.titleSmall,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (nearby.isEmpty()) {
                                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                                    }
                                }
                                if (nearby.isEmpty()) {
                                    Text(
                                        "手机和电脑连同一 Wi-Fi 或同一热点，并运行 Windows 胖嘟连接助手即可自动出现；跨网请直接点下方「实时扫码添加」。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                } else {
                                    nearby.forEach { found ->
                                        val existing = vm.computers.firstOrNull {
                                            it.fingerprint == found.fingerprint && it.isTunnel
                                        }
                                        OutlinedCard(
                                            onClick = {
                                                val merged = existing?.copy(
                                                    host = found.host,
                                                    altHost = found.altHost,
                                                    port = found.port,
                                                    relay = found.relay.ifBlank { existing.relay }
                                                ) ?: found.toComputer()
                                                if (existing != null) {
                                                    vm.remember(merged)
                                                    vm.select(merged)
                                                } else {
                                                    edit = merged
                                                }
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                                Icon(Icons.Outlined.Computer, null, tint = Color(0xFF14965B))
                                                Column(Modifier.padding(horizontal = 10.dp).weight(1f)) {
                                                    Text(found.name, style = MaterialTheme.typography.titleSmall)
                                                    Text(
                                                        "${found.host}:${found.port} · 免配置直连" +
                                                            (if (found.relayOnline) " · 跨网中继在线" else "") +
                                                            (if (existing?.pairedPhone?.isNotBlank() == true) " · 已配对" else ""),
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                                Text(
                                                    if (existing?.pairedPhone?.isNotBlank() == true) "直接连接" else if (existing != null) "已保存" else "添加",
                                                    color = MaterialTheme.colorScheme.primary,
                                                    style = MaterialTheme.typography.labelLarge
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if(vm.computers.isNotEmpty())Text("已保存的电脑",style=MaterialTheme.typography.titleMedium)
                        val slots=remember { ListPresenceSlots() }
                        vm.computers.sortedByDescending{it.lastConnected}.forEach{device->
                            OutlinedCard(onClick={vm.select(device)},modifier=Modifier.fillMaxWidth()){
                                Row(Modifier.padding(16.dp),verticalAlignment=Alignment.CenterVertically){
                                    Icon(Icons.Outlined.Computer,null)
                                    Column(Modifier.padding(horizontal=12.dp).weight(1f)){
                                        Text(device.name,style=MaterialTheme.typography.titleMedium)
                                        Text(device.host+" · "+(if(device.isTunnel)"免配置加密" else "SSH")+" · "+
                                            if(device.pairedPhone.isNotBlank())"已配对" else "仅书签",style=MaterialTheme.typography.bodySmall)
                                        if(device.lastConnected>0L)Text("上次连接 "+DateFormat.getDateTimeInstance(DateFormat.SHORT,DateFormat.SHORT).format(Date(device.lastConnected)),style=MaterialTheme.typography.labelSmall)
                                        key(device.id) { SavedPresence(device,vm,slots) }
                                    }
                                    Text(if(desktopMode)"选择" else "连接",color=MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                        ComputerSetup(vm,desktopMode,::scan,::pickImage,
                            pair={vm.status="";pairingGuide=true},
                            manual={vm.status="";edit=Computer()})
                        if(!desktopMode && vm.slot==1)NativeDesktopEntry(::chooseDesktop)
                    }
                    desktopMode->{
                        DesktopLogin(pc,vm,{edit=pc}, onOpenFastDesktop = { launchUnifiedRemoteDesktop(context, scope, pc) })
                    }
                    else->key(pc.id,vm.stagedVisit?.id,vm.visitSelection){
                        PcLogin(
                            pc, vm, form, { edit=pc }, { confirmRemove=true },
                            ownInbox.filter{it.matches(pc)},
                            openDesktop = { launchUnifiedRemoteDesktop(context, scope, pc) },
                            onOpenFastDesktop = { launchUnifiedRemoteDesktop(context, scope, pc) },
                            onOpenMappedTerminal = { onOpenMappedTerminal(pc) }
                        )
                    }
                }
                Spacer(Modifier.height(18.dp))
              }
            }
        }
    }
    if(confirmRemove&&pc!=null) AlertDialog(onDismissRequest={confirmRemove=false},title={Text("移除这台电脑？")},text={Text("两个槽中连接这台电脑的会话都会断开，并删除本机为它创建的密钥。电脑端的授权列表需另行清理。")},confirmButton={TextButton({vm.forget(pc);confirmRemove=false}){Text("移除")}},dismissButton={TextButton({confirmRemove=false}){Text("取消")}})
    pendingSlot?.let { slot ->
        AlertDialog(onDismissRequest = { pendingSlot = null },
            title = { Text("切换到槽 $slot？") },
            text = { Text("切换会中断未完成的文件传输。SSH 终端会保留连接。") },
            confirmButton = { TextButton({ pendingSlot = null; showSlot(slot) }) { Text("切换") } },
            dismissButton = { TextButton({ pendingSlot = null }) { Text("留在这里") } })
    }
    if(leaving) AlertDialog(onDismissRequest={leaving=false},title={Text("断开当前会话？")},text={Text(if(terminalFiles?.running == true)"文件传输会中断，SSH 终端也会断开。" else if(vm.hosted)"电脑托管的智能体会继续运行。需要结束时，请在电脑上停止。" else "关闭连接可能中止远程程序。")},confirmButton={TextButton({vm.disconnect();leaving=false}){Text("断开")}},dismissButton={TextButton({leaving=false}){Text("继续")}})
    vm.review?.let{value->
        AlertDialog(onDismissRequest={vm.approve(false)},title={Text("核对电脑身份")},text={Column{Text("请在自己的电脑上核对这串 SSH 指纹。只有完全一致才能继续。");SelectionContainer{Text(value,fontFamily=FontFamily.Monospace)}}},confirmButton={TextButton({vm.approve(true)}){Text("已核对，一致")}},dismissButton={TextButton({vm.approve(false)}){Text("取消")}})
    }
}

@Composable private fun ColumnScope.PcEditor(initial:Computer,existing:Boolean,onSave:(Computer)->Unit){
    var name by remember{mutableStateOf(initial.name)}
    var host by remember{mutableStateOf(initial.host)}
    var alt by remember{mutableStateOf(initial.altHost)}
    var user by remember{mutableStateOf(initial.user)}
    var ssh by remember{mutableStateOf(initial.port.toString())}
    var relay by remember{mutableStateOf(initial.relay)}
    var error by remember{mutableStateOf("")}
    @Composable fun field(label:String,value:String,update:(String)->Unit)=OutlinedTextField(value,{if(it.length<=253)update(it)},Modifier.fillMaxWidth(),label={Text(label)},singleLine=true)
    // The submit button must stay above the keyboard even on compact displays.
    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(when{
            initial.pairedPhone.isNotEmpty()->"已配对的电脑可以更新地址或中继。更换账号或端口需重新配对。"
            else->"保存为书签，方便下次选择。登录和授权在下一步完成。"
        },style=MaterialTheme.typography.bodyMedium,modifier=Modifier.testTag("pc-bookmark-notice"))
        field("电脑备注（默认使用用户名）",name){name=it}
        field("主机名或 IP 地址",host){host=it}
        field("备用地址或 IPv6（可选）",alt){alt=it}
        field("Windows 用户名",user){user=it}
        field(if(initial.isTunnel)"免配置直连端口" else "SSH 端口",ssh){ssh=it}
        if(initial.isTunnel) field("跨网加密中继地址（可选，如 https://relay.example.com/pangdu-relay）",relay){relay=it}
        val missing=when {
            host.isBlank()->"请在电脑助手中查找主机名或 IP 地址。"
            !initial.isTunnel && name.isBlank() && user.isBlank()->"请填写 Windows 用户名，或先给这台电脑加个备注。"
            !initial.isTunnel && user.isBlank()->"可稍后补填 Windows 用户名，登录前需要填写。"
            else->null
        }
        if(missing!=null) Text(missing,style=MaterialTheme.typography.bodySmall,
            color=MaterialTheme.colorScheme.primary,modifier=Modifier.testTag("pc-editor-missing"))
        if(initial.fingerprint.isNotEmpty()){
            Text("只保存本人电脑生成的连接码。请与电脑上显示的主机指纹逐字核对。")
            SelectionContainer{Text(initial.fingerprint,fontFamily=FontFamily.Monospace,fontSize=13.sp)}
        }
        Spacer(Modifier.height(8.dp))
    }
    if(error.isNotEmpty())Text(error,color=MaterialTheme.colorScheme.error)
    Button({
        runCatching{onSave(initial.copy(name=Computer.displayName(name,user),host=host.trim(),altHost=alt.trim(),user=user.trim(),port=ssh.toIntOrNull()?:0,relay=if(initial.isTunnel)relay.trim() else "").checked())}
            .onFailure{error=it.message?:"请检查输入"}
    },Modifier.fillMaxWidth()){Text(if(existing)"更新这台电脑" else if(initial.fingerprint.isEmpty())"保存电脑" else "指纹一致，保存电脑")}
}

@Composable private fun NativeDesktopEntry(open:()->Unit) {
    OutlinedCard(onClick=open,modifier=Modifier.fillMaxWidth().testTag("desktop-open")){
        Row(Modifier.padding(16.dp),verticalAlignment=Alignment.CenterVertically) {
            Icon(Icons.Outlined.DesktopWindows,null,tint=MaterialTheme.colorScheme.primary)
            Column(Modifier.padding(start=12.dp).weight(1f)) {
                Text("远程桌面 60FPS",style=MaterialTheme.typography.titleMedium)
                Text("选择电脑一键全屏操控（已自动同步统一密码）",style=MaterialTheme.typography.bodySmall)
            }
            Text("进入",color=MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable private fun BookmarkStatus(pc:Computer) {
    Text(if(pc.user.isBlank())"已存书签 · 还需填写登录账号"
        else if(pc.fingerprint.isBlank())"已存书签 · 先与电脑核对完整身份，确认后再登录。"
        else "已存书签 · 配对后可免同意一键进远程桌面和终端。",
        style=MaterialTheme.typography.bodySmall,modifier=Modifier.testTag("pc-bookmark-status"))
}

@Composable private fun DesktopLogin(
    pc:Computer,
    vm:ComputerSession,
    edit:()->Unit,
    onOpenFastDesktop:()->Unit = {}
) {
    Card(Modifier.fillMaxWidth().testTag("desktop-login")){
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){
            Text(pc.name,style=MaterialTheme.typography.titleLarge)
            DeviceCode.of(pc)?.let{Text("设备码 "+DeviceCode.format(it),fontFamily=FontFamily.Monospace)}
            Text(if(pc.isTunnel) pc.host+":"+pc.port+" · 免配置加密" else pc.host+" · SSH "+pc.port,style=MaterialTheme.typography.bodyMedium)
            if(pc.user.isNotBlank() && pc.user!=pc.name)Text(pc.user,style=MaterialTheme.typography.bodySmall)
        }
    }
    if(pc.isTunnel && pc.relay.isNotBlank()) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                Computer.ROUTE_AUTO to "自动（直连优先）",
                Computer.ROUTE_DIRECT to "仅局域网直连",
                Computer.ROUTE_RELAY to "仅加密中继"
            ).forEach { (policy, label) ->
                FilterChip(
                    selected = pc.routePolicy == policy,
                    onClick = { if (pc.routePolicy != policy) vm.remember(pc.copy(routePolicy = policy)) },
                    label = { Text(label) }
                )
            }
        }
    }
    Button(
        onClick = onOpenFastDesktop,
        modifier = Modifier.fillMaxWidth().testTag("desktop-connect"),
        shape = RoundedCornerShape(14.dp)
    ) { Text("全屏进入 60FPS 远程桌面（免电脑确认）", fontSize = 14.sp) }
    if(pc.pairedPhone.isNotEmpty()) {
        PairedConnectionTools(pc,vm) { PresenceButton(pc,vm) }
    } else BookmarkStatus(pc)
    if(pc.user.isNotBlank())TextButton(edit){Text("编辑电脑")}
}

@Composable private fun PcLogin(
    pc:Computer,
    vm:ComputerSession,
    form:ComputerForm,
    edit:()->Unit,
    remove:()->Unit,
    inbox:List<PcRequest>,
    openDesktop:()->Unit,
    onOpenFastDesktop:()->Unit = {},
    onOpenMappedTerminal:()->Unit = {}
){
    var password by remember(pc.id){mutableStateOf("")}
    var useKey by remember(pc.id,vm.hasKey,vm.preferKey){mutableStateOf(vm.hasKey && vm.preferKey)}
    val isTunnel=pc.isTunnel
    val files=form.tool==ComputerTool.FILES
    val agent=form.agent.takeIf{form.tool==ComputerTool.AI}
    val keep=agent!=null && (isTunnel || vm.slot==2 || form.hosted || agent.hostedOnly)
    val verified=pc.fingerprint.isNotEmpty()
    val canLogin=verified && (if(isTunnel) pc.pairedPhone.isNotBlank() else pc.user.isNotBlank() && (useKey || password.isNotEmpty()))
    var options by remember{mutableStateOf(false)}
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(if(isTunnel) pc.host+":"+pc.port+" · 免配置加密" else pc.host+" · SSH "+pc.port,
            Modifier.weight(1f), style=MaterialTheme.typography.titleSmall)
        CheckConnectionButton(pc, useKey, password) { password = "" }
        AgentHistoryMenu(vm, pc.id)
    }
    if(isTunnel && pc.relay.isNotBlank()) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                Computer.ROUTE_AUTO to "自动（直连优先）",
                Computer.ROUTE_DIRECT to "仅局域网直连",
                Computer.ROUTE_RELAY to "仅加密中继"
            ).forEach { (policy, label) ->
                FilterChip(
                    selected = pc.routePolicy == policy,
                    onClick = { if (pc.routePolicy != policy) vm.remember(pc.copy(routePolicy = policy)) },
                    label = { Text(label) },
                    modifier = Modifier.testTag("pc-route-$policy")
                )
            }
        }
    }
    if(pc.pairedPhone.isNotEmpty()) {
        if (pc.isTunnel) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = onOpenFastDesktop,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(14.dp)
                ) { Text("全权远程桌面", fontSize = 13.sp) }
                FilledTonalButton(
                    onClick = onOpenMappedTerminal,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(14.dp)
                ) { Text("映射终端 · 传文件", fontSize = 13.sp) }
            }
        }
        PairedConnectionTools(pc,vm) { PresenceButton(pc,vm) }
    } else BookmarkStatus(pc)
    if(vm.slot==1) ComputerToolPicker(form,openDesktop){ vm.discardMaterial(); vm.status="" }
    else Text("槽 2 · 托管 AI",style=MaterialTheme.typography.titleSmall)
    if(agent!=null) {
        vm.material?.let { item ->
            UploadDraftChip(item, if (keep) "接入托管 AI 后，预览并提问" else "请开启电脑托管，或移除材料", vm::discardMaterial)
        }
        if(pc.pairedPhone.isNotEmpty()) vm.agentHistory.firstOrNull { it.hosted && it.resumeTag.isNotEmpty() }?.let { previous ->
            ResumeHostedAction(previous,canLogin) {
                vm.rejoin(pc.id,previous.id,password,useKey,form.resume && keep)
                password=""
            }
        }
        AgentToolChooser(form,vm.inventory,canLogin,inspect={
            vm.connect(password,useKey,null,"",inspect=true)
            password=""
        }, readProject=if(pc.pairedPhone.isEmpty()) null else ({
            vm.inspectWorkspace(password, useKey, reviewNow=true)
            password=""
        }))
    }
    if(keep && pc.pairedPhone.isEmpty()) {
        Text(if(isTunnel)"请先在电脑「直连与中继」生成免配置配对码，返回上一页扫码。"
            else "托管任务需要配对。请在电脑助手选择「配对手机」，返回上一页扫码。",
            style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.primary,
            modifier=Modifier.testTag("pc-host-pair-first"))
    }
    if(!isTunnel && pc.user.isBlank())Text("请先在「编辑电脑」中填写 Windows 用户名。")
    else {
        if(!isTunnel && pc.name!=pc.user) Text("Windows · "+pc.user,style=MaterialTheme.typography.bodySmall)
        if(isTunnel) Text("免配置加密通道 · 无需 OpenSSH 或 Windows 密码"+(if(pc.relay.isNotBlank())" · 已配置跨网中继" else ""),
            style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.primary,modifier=Modifier.testTag("pc-tunnel-badge"))
        if(!isTunnel && pc.fingerprint.isNotEmpty()){
            if(vm.hasKey)Row(verticalAlignment=Alignment.CenterVertically){
                Switch(useKey,{useKey=it;password="";form.resume=false},Modifier.testTag("pc-use-key"));Text("  使用手机密钥")
            }
            if(!useKey)OutlinedTextField(password,{password=it},Modifier.fillMaxWidth().testTag("pc-password"),label={Text("登录密码 · 仅本次使用")},singleLine=true,visualTransformation=PasswordVisualTransformation())
        }
        if(!files) inbox.forEach { item ->
            OutlinedCard(Modifier.fillMaxWidth()){
                Column(Modifier.padding(12.dp)){
                    Text("来自聊天 · 槽 "+item.slot+" · "+item.agent.label,style=MaterialTheme.typography.titleMedium)
                    Text(item.dir,style=MaterialTheme.typography.bodySmall)
                    Text(item.prompt,maxLines=4)
                    Row{
                        val needsHost=isTunnel || item.agent.hostedOnly || item.slot==2
                        TextButton({vm.connect(password,useKey,item.agent,item.dir,keep=needsHost,request=item);password=""},
                            enabled=canLogin && (!needsHost || pc.pairedPhone.isNotBlank())){Text("连接后确认")}
                        TextButton({PcRequests.reject(item.id,vm.slot)}){Text("拒绝")}
                    }
                }
            }
        }
        if(agent!=null && keep && (isTunnel || useKey) && pc.pairedPhone.isNotEmpty()){
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("断网后自动接回",Modifier.weight(1f))
                Switch(form.resume,{ form.resume=it },Modifier.testTag("pc-auto-resume"))
            }
            if(form.resume) Text("仅限本次托管，最多重试 3 次。不重发指令。",style=MaterialTheme.typography.bodySmall)
        }
        if(!verified && vm.slot==2) {
            Text("槽 2 需要已配对的电脑。请返回电脑列表，选择「配对手机」。",style=MaterialTheme.typography.bodySmall)
        } else if(!verified) {
            // The first handshake only reveals the host fingerprint. Never start a shell here.
            Button({vm.connect("",false,null,"")},Modifier.fillMaxWidth()){Text("先核对电脑身份")}
        } else if(files) {
            val activity = androidx.activity.compose.LocalActivity.current
            DisposableEffect(vm, activity) {
                onDispose { if (activity?.isChangingConfigurations != true) vm.discardUpload() }
            }
            FileTransferPanel(pc,useKey,password,inline=true,uploadSession=vm,onMaterial={ name, text ->
                if (vm.prepareMaterial(pc, name, text)) {
                    form.tool = ComputerTool.AI
                    form.hosted = true
                    password = ""
                } else vm.status = "电脑或文件已变化，请重新选择"
            }){password=""}
        } else {
            Button({
                vm.connect(password,useKey,agent,if(agent==null)"" else form.directory.trim(),keep,
                    autoResume=keep && form.resume && (isTunnel || useKey))
                password=""
            },Modifier.fillMaxWidth().testTag("pc-connect"),enabled=canLogin && (vm.material==null || keep) &&
                (!keep || pc.pairedPhone.isNotEmpty()) && (agent==null || form.directory.isNotBlank())) {
                Text(if(agent==null)"连接终端" else if(keep)"接入 "+agent.label else "连接 "+agent.label)
            }
        }
        if(!files&&agent==null&&verified){
            val label=vm.terminalLabel(pc.id)
            OutlinedButton({vm.connect(password,useKey,null,"",preview=true);password=""},Modifier.fillMaxWidth()){
                Text(if(label==null)"连接电脑托管的终端" else "接回原终端 · $label")
            }
            Text("断开后电脑终端继续运行。每次连接都要在电脑核对，默认只读。",style=MaterialTheme.typography.bodySmall)
            if(label!=null)TextButton({vm.forgetTerminal(pc.id)}){Text("放弃接回，改连新终端")}
        }
        if(!isTunnel) {
            TextButton({options=!options}){Text(if(options)"收起密钥管理" else "免密码登录")}
            if(options){
                Text("在手机安全密钥库中创建专用密钥。可重新扫码配对并申请密钥登录，或将下方公钥交给本人电脑的 OpenSSH 管理员。",style=MaterialTheme.typography.bodySmall)
                OutlinedButton({vm.key()}){Text(if(vm.hasKey)"查看手机公钥" else "生成公钥")}
                if(vm.publicLine.isNotEmpty())SelectionContainer{Text(vm.publicLine,fontSize=12.sp,fontFamily=FontFamily.Monospace)}
            }
        }
    }
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
        TextButton(edit){Text("编辑电脑")};TextButton(remove){Text("移除")}
    }
}

@Composable private fun ColumnScope.SessionConsole(vm:ComputerSession, leaving:Boolean, terminalFiles:TerminalFilesState?,
    confirmDisconnect:()->Unit, otherSlot:()->Unit){
    vm.projectReview?.let { review ->
        ProjectReviewDialog(review, vm.material?.name)
    }
    val draftState = vm.consoleDraft
    var draft by draftState
    val scroll=rememberScrollState()
    val density=LocalDensity.current.density
    var confirmEnd by remember{mutableStateOf(false)}
    vm.proposal?.let { item ->
        var share by remember(item.id){mutableStateOf(false)}
        AlertDialog(onDismissRequest={vm.disconnect()},title={Text("发送到 "+item.pcName+" · 槽 "+item.slot+"？")},
            text={Column(Modifier.verticalScroll(rememberScrollState())){
                Text(item.agent.label+" · "+item.host)
                Text(item.dir)
                HorizontalDivider(Modifier.padding(vertical=10.dp))
                SelectionContainer{Text(item.prompt)}
                Row(verticalAlignment=Alignment.CenterVertically){
                    Checkbox(share,{share=it})
                    Text("将本次回复分享给原聊天模型（最多 4000 字）。模型写进聊天的内容会保留。")
                }
                if(!vm.ready)Text("正在等待智能体…")
                TextButton(otherSlot){Text("稍后确认，查看槽 "+(3-vm.slot))}
            }},
            confirmButton={TextButton({if(vm.proposal===item)vm.decideProposal(true,share)},enabled=vm.ready&&!vm.awaiting){Text("仅本次发送")}},
            dismissButton={TextButton({if(vm.proposal===item){vm.decideProposal(false);vm.disconnect()}}){Text("拒绝任务")}})
    }
    if(confirmEnd)AlertDialog(onDismissRequest={confirmEnd=false},title={Text("结束电脑上槽 "+vm.slot+" 的智能体？")},
        text={Text("当前任务也会停止。希望稍后继续，请只断开连接。")},
        confirmButton={TextButton({confirmEnd=false;vm.endHosted()}){Text("结束会话")}},
        dismissButton={TextButton({confirmEnd=false}){Text("取消")}})
    // Follow live text only when the reader has not scrolled up.
    var follow by remember(vm.activeVisit,vm.mode) { mutableStateOf(true) }
    LaunchedEffect(scroll) {
        snapshotFlow { scroll.isScrollInProgress to (scroll.maxValue - scroll.value) }
            .collect { (moving,distance) -> if(moving) follow=distance < 40*density }
    }
    LaunchedEffect(scroll,follow) {
        if(follow) snapshotFlow { scroll.maxValue }.collect { bottom ->
            if(!scroll.isScrollInProgress) scroll.scrollTo(bottom)
        }
    }
    Row(verticalAlignment=Alignment.CenterVertically){
        Column(Modifier.weight(1f)) {
            if(vm.connected && vm.routeDescription.isNotEmpty()) Text(vm.routeDescription,
                style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.primary)
            Text(vm.status,style=MaterialTheme.typography.labelMedium,maxLines=3)
            if(vm.desktop && vm.displayStats.isNotEmpty()) Text(vm.displayStats,style=MaterialTheme.typography.labelSmall)
        }
        if(vm.desktop && vm.profileAvailable) Box {
            var profiles by remember{mutableStateOf(false)}
            TextButton({profiles=true}){Text(vm.desktopProfile.title)}
            DropdownMenu(profiles,{profiles=false}) {
                DisplayProfile.entries.forEach { option ->
                    DropdownMenuItem(text={Text(option.title)},onClick={vm.desktopProfile=option;profiles=false})
                }
            }
        }
        if(vm.hosted&&vm.ready)TextButton({confirmEnd=true}){Text("结束托管")}
        TextButton({if(terminalFiles?.running == true) confirmDisconnect() else vm.disconnect()}){Text(when{vm.starting->"取消";vm.desktop->"立即断开";else->"断开"})}
    }
    if(vm.starting)LinearProgressIndicator(Modifier.fillMaxWidth())
    if(vm.desktop){
        DesktopCanvas(vm.image,vm.frameId,vm.control,vm.frameStalled,vm.extendedInput,
            vm.desktopOffer,vm::resolveDesktopOffer,vm::gesture)
        return
    }
    if (terminalFiles != null) {
        TerminalFiles(checkNotNull(vm.selected), vm.hasKey, vm.preferKey, terminalFiles)
        if (terminalFiles.open) return
    }
    Box(Modifier.weight(1f).fillMaxWidth().background(Color(0xff19182a),RoundedCornerShape(18.dp)).onSizeChanged{vm.resize((it.width/(8*density)).toInt(),(it.height/(20*density)).toInt())}.padding(12.dp).verticalScroll(scroll)){
        SelectionContainer{Text(vm.terminal,color=Color(0xffeeeaff),fontFamily=FontFamily.Monospace,fontSize=13.sp,lineHeight=20.sp)}
    }
    if(vm.viewing){
        if(vm.terminalCanAsk)OutlinedButton({vm.hostedInput()},Modifier.fillMaxWidth(),enabled=!leaving){
            Text("申请输入 · 需电脑允许")
        }
        if(vm.terminalCanWrite){
            var line by remember(vm.inputRevision){mutableStateOf("")}
            Row(Modifier.padding(vertical=6.dp),verticalAlignment=Alignment.CenterVertically){
                OutlinedTextField(line,{if(TerminalViewer.validLine(it))line=it},Modifier.weight(1f),
                    singleLine=true,enabled=!vm.terminalSending&&!leaving,label={Text("单行输入 · 发送后回车")})
                Button({if(vm.hostedInput(line))line=""},enabled=!vm.terminalSending&&!leaving){
                    Text(if(line.isEmpty())"回车" else "发送")
                }
            }
        }
        return
    }
    vm.report?.let { report ->
        ReportAction(report,vm.savingReport,vm.reportReceipt) { vm.saveReport(report) }
    }
    if(vm.mode==null && vm.ready) TerminalShortcutRow(vm::terminalKey)
    if(vm.mode!=null && vm.connected && vm.ready) AgentNotificationSettings()
    vm.permission?.let { request ->
        AgentApproval(request) { option -> if(vm.permission===request)vm.decide(option) }
    } ?: AgentTimeline(vm.events)
    val speech = if (vm.mode != null && vm.activeVisit != null && vm.connected && vm.ready &&
        !vm.awaiting && vm.permission == null && vm.proposal == null && !confirmEnd && !leaving) {
        rememberAgentDictation(vm, draftState)
    } else null
    if (speech != null) ChatDictationStatus(speech.state, speech.cancel)
    val material = vm.material?.takeIf { vm.mode != null && vm.hosted && it.forComputer(vm.selected) }
    val target = vm.materialTarget
    var review by remember(material, target) { mutableStateOf(false) }
    if (material != null) {
        UploadDraftChip(material, when {
            draft.length > material.available -> "问题超出 ${draft.length - material.available} 字，请精简"
            target == null && vm.ready && !vm.awaiting -> "请核对托管版本或移除材料"
            else -> "仅本次 · 正文 ${material.text.length} 字"
        }, vm::discardMaterial)
        if (review && target != null) {
            val question = draft.ifBlank { UploadDraft.DEFAULT_QUESTION }
            UploadReview(material, question, checkNotNull(vm.mode).label, checkNotNull(vm.selected).name,
                dismiss = { review = false },
                confirm = {
                    if (vm.sendMaterial(material, target, question)) draft = ""
                    review = false
                })
        }
    }
    Row(Modifier.padding(vertical=6.dp),verticalAlignment=Alignment.CenterVertically){
        OutlinedTextField(draft,{if(it.length<=16000)draft=it},Modifier.weight(1f).testTag("pc-console-draft"),maxLines=4,
            enabled=vm.mode==null || vm.activeVisit!=null,placeholder={Text(if(vm.mode==null)"输入终端内容" else if(material!=null)"希望 AI 分析什么？" else "输入任务")})
        if (speech != null) ChatDictationButton(speech.state, true, speech.microphone)
        else TextButton({vm.stop()},Modifier.testTag("pc-stop-task"),enabled=vm.ready&&(vm.mode==null||vm.awaiting)){Text("停止")}
        if (material != null) {
            Button({ review = true }, Modifier.testTag("pc-review-upload"),
                enabled = speech?.state?.active != true && target != null && draft.length <= material.available && !leaving) {
                Text("预览")
            }
        } else Button({vm.send(draft);draft=""},Modifier.testTag("pc-send-task"),enabled=speech?.state?.active!=true && vm.ready&&!vm.awaiting&&(vm.mode==null||draft.isNotBlank())){Text("发送")}
    }
}
@Composable private fun DirectHelp(){
    Text("免配置快速连接（推荐）",style=MaterialTheme.typography.titleMedium)
    Text("无需安装或开启 OpenSSH，也无需 Windows 管理员权限或登录密码。直接运行 Windows 端「胖嘟连接助手」，程序会自动启动同网/热点直连与跨网加密中继。")
    Text("同一 Wi-Fi 或手机热点",style=MaterialTheme.typography.titleMedium)
    Text("手机与电脑连同一 Wi-Fi，或由手机/电脑任意一方开热点互通时，打开「设备 / 我的电脑」即可自动在顶部看到在线电脑；首次绑定请点电脑端「免配置扫码配对」，用手机实时扫一扫并在电脑点「批准配对」。")
    Text("跨网连接（4G/5G 远程回家）",style=MaterialTheme.typography.titleMedium)
    Text("完成一次免配置配对后，只要电脑端运行并保持跨网中继在线，外出用 4G/5G 也能直接连接电脑终端、托管 AI、文件互传与远程桌面。中继仅透传端到端密文（ECDH + AES-GCM），无法解密任何内容。")
    Text("终端与双槽托管智能体",style=MaterialTheme.typography.titleMedium)
    Text("两个智能体可同时运行。电脑端分别启动槽 1 和槽 2，手机选好电脑后切换相同槽位，互不干扰。配对后点「读取托管项目」即可自动填入工具和工作目录，断线也能随时接回。")
    Text("文件互传与远程桌面",style=MaterialTheme.typography.titleMedium)
    Text("文件互传支持手机与电脑双向收发并核对回执；远程桌面每次查看与操控均需在电脑端核对六位码并分开授权，退出页面即自动断开。")
    Text("传统 OpenSSH 兼容模式",style=MaterialTheme.typography.titleMedium)
    Text("仅当你需要手动接入已有 SSH 服务器时，才需在电脑助手点「高级设置」查看传统 OpenSSH 配置，日常使用完全不需要。")
}
