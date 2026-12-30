package cn.pocket.assistant

import android.graphics.Bitmap
import android.content.ContentValues
import android.provider.MediaStore
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import cn.pocket.assistant.integrations.weixin.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** QR code is encoded locally; explicit saving writes only this image, without reading the gallery. */
@Composable
fun WeixinConnectionScreen(connectionId: String = "weixin-local", onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val state by WeixinGatewayController.state.collectAsState()
    val client = remember { WeixinClient() }
    var qr by remember(connectionId) { mutableStateOf<WeixinQr?>(null) }
    var pollBase by remember(connectionId) { mutableStateOf(WeixinProtocol.BASE_URL) }
    var job by remember { mutableStateOf<Job?>(null) }
    var working by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var needsCode by remember { mutableStateOf(false) }
    var verification by remember { mutableStateOf("") }
    var confirmUnbind by remember { mutableStateOf(false) }
    var savingQr by remember { mutableStateOf(false) }
    LaunchedEffect(connectionId) { WeixinGatewayController.load(context, connectionId) }
    DisposableEffect(connectionId) { onDispose { job?.cancel() } }
    BackHandler { job?.cancel(); onBack() }
    fun cancelLogin() { job?.cancel(); job = null; working = false; needsCode = false; qr = null; notice = "扫码等待已取消，原绑定未改变。" }
    fun login(newQr: Boolean) {
        if (working) return
        working = true; notice = "正在连接微信授权服务…"
        job = scope.launch {
            try {
                if (newQr) { qr = client.startLogin(); pollBase = WeixinProtocol.BASE_URL; verification = ""; needsCode = false }
                val currentQr = qr ?: return@launch
                val expires = System.currentTimeMillis() + 8 * 60_000
                var code: String? = verification.trim().takeIf { it.isNotEmpty() }
                while (currentCoroutineContext().isActive && System.currentTimeMillis() < expires) {
                    notice = if (code == null) "用微信扫描下方二维码并确认，等待授权…" else "正在提交微信验证码…"
                    val result = try { client.pollLogin(currentQr.key, pollBase, code) }
                        catch (e: WeixinApiException) { throw e }
                        catch (_: java.io.IOException) { notice = "微信授权连接暂时中断，正在继续等待…"; delay(2000); continue }
                    code = null
                    when (result.status) {
                        "confirmed" -> { WeixinGatewayController.bind(context, connectionId, requireNotNull(result.account)); qr = null; needsCode = false; verification = ""; notice = ""; return@launch }
                        "expired", "verify_code_blocked" -> { qr = null; needsCode = false; notice = "二维码已过期或验证次数过多，请重新获取。"; return@launch }
                        "need_verifycode" -> { needsCode = true; notice = "请输入微信手机页面显示的验证码，再继续验证。"; return@launch }
                        "scaned_but_redirect" -> { pollBase = WeixinProtocol.trustedBase("https://${result.redirectHost}") }
                        "binded_redirect" -> { notice = "微信提示此机器人已绑定，请使用现有绑定或重新获取二维码。"; return@launch }
                        "wait", "scaned" -> Unit
                        else -> { notice = "微信返回暂未支持的授权步骤，请在微信处理后重新获取二维码。"; return@launch }
                    }
                    delay(1000)
                }
                notice = "扫码等待超时，请重新获取二维码。"; qr = null
            } catch (e: CancellationException) { throw e }
            catch (e: WeixinApiException) { notice = e.message.orEmpty() }
            catch (_: Exception) { notice = "微信授权未完成，请检查网络后重试；原绑定未覆盖。" }
            finally { working = false }
        }
    }
    val own = state.takeIf { it.connectionId == connectionId } ?: WeixinGatewayState(connectionId)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TextButton(onClick = { job?.cancel(); onBack() }) { Text("‹ 连接中心") }
        Text("微信 · 手机直连", style = MaterialTheme.typography.titleLarge)
        Text("微信机器人只接收绑定账号的单聊文字，交给所选模型处理后回复原会话。不读取好友列表或群聊，也不能用你的个人身份代发。", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("weixin-identity"))
        Text(weixinReception(own), style = MaterialTheme.typography.labelLarge, modifier = Modifier.testTag("weixin-reception"))
        Text(own.status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.testTag("weixin-status"))
        if (own.lastDeliveryNotice.isNotBlank()) Text("最近任务：${own.lastDeliveryNotice}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("weixin-last-delivery"))
        if (!own.listening) Text(if (own.bound) "重新扫码成功后会替换本机绑定，并关闭原账号的工具授权。" else "请用自己的微信扫码确认，返回胖嘟后点“开启消息接收”。扫码本身不会开启收信。", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { login(true) }, enabled = !working && !own.listening) { Text(if (own.bound) "重新扫码绑定" else "获取登录二维码") }
            if (working || qr != null) OutlinedButton(onClick = ::cancelLogin) { Text("取消扫码") }
        }
        qr?.let { value ->
            val bitmap = remember(value.content) { runCatching {
                val matrix = MultiFormatWriter().encode(value.content, BarcodeFormat.QR_CODE, 480, 480,
                    mapOf(EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.MARGIN to 2))
                Bitmap.createBitmap(480, 480, Bitmap.Config.ARGB_8888).apply {
                    setPixels(IntArray(480 * 480) { i -> if (matrix[i % 480, i / 480]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }, 0, 480, 0, 0, 480, 480)
                }
            }.getOrNull() }
            if (bitmap != null) Image(bitmap.asImageBitmap(), "微信授权二维码", Modifier.size(240.dp).align(Alignment.CenterHorizontally).testTag("weixin-login-qr"))
            else Text("二维码暂时无法显示，请重新获取。", color = MaterialTheme.colorScheme.error)
            OutlinedButton(onClick = {
                val image = bitmap ?: return@OutlinedButton
                savingQr = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            val resolver = context.contentResolver
                            val values = ContentValues().apply {
                                put(MediaStore.Images.Media.DISPLAY_NAME, "胖嘟-微信授权-${System.currentTimeMillis()}.png")
                                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Pangdu")
                                put(MediaStore.Images.Media.IS_PENDING, 1)
                            }
                            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("相册未创建文件")
                            try {
                                resolver.openOutputStream(uri)?.use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) } ?: error("相册未打开文件")
                                resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
                            } catch (e: Exception) { runCatching { resolver.delete(uri, null, null) }; throw e }
                        }
                        notice = "二维码已保存到相册。打开微信“扫一扫 → 相册”选择该图并确认；二维码过期后请重新获取。"
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { notice = "二维码未能保存，请检查相册或存储空间后重试。" }
                    finally { savingQr = false }
                }
            }, enabled = bitmap != null && !savingQr, modifier = Modifier.align(Alignment.CenterHorizontally).testTag("weixin-save-qr")) { Text(if (savingQr) "正在保存…" else "保存二维码到相册") }
            Text("同一台手机可先保存二维码，再到微信“扫一扫 → 相册”识别。确认后返回胖嘟。二维码和验证码请勿转发，用完请删除相册中的二维码。", style = MaterialTheme.typography.bodySmall)
        }
        if (needsCode) {
            OutlinedTextField(verification, { verification = it.filter(Char::isDigit).take(12) }, label = { Text("微信显示的验证码") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Button(onClick = { login(false) }, enabled = !working && verification.isNotBlank()) { Text("继续验证") }
        }
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (notice.isNotBlank()) Text(notice, style = MaterialTheme.typography.bodySmall)
        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text("允许微信使用手机与家电工具"); Text("默认关闭。更改授权会取消当前微信任务。", style = MaterialTheme.typography.bodySmall) }
            Switch(own.phoneControlAllowed, { allowed -> runCatching { WeixinGatewayController.setPhoneControlAllowed(context, connectionId, allowed) }.onFailure { notice = "授权设置未保存，请重试。" } }, enabled = own.bound && !working)
        }
        Text(REMOTE_TOOL_SCOPE, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("weixin-tool-scope"))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { WeixinGatewayController.start(context, connectionId) }, enabled = own.bound && !own.listening && !working) { Text("开启消息接收") }
            OutlinedButton(onClick = { WeixinGatewayController.stop(context) }, enabled = own.listening) { Text("停止接收") }
        }
        Text("测试收信与回复", style = MaterialTheme.typography.titleSmall)
        Text("开启接收并等到连接在线。$DIRECT_CHAT_TEST", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("weixin-reply-test"))
        Text(DELIVERY_LIMIT, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("weixin-delivery-limit"))
        Text("在微信发送 /stop 只取消当前微信任务。停止接收也会取消任务，但保留绑定和工具授权。系统停止服务后需重新开启接收。", style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { confirmUnbind = true }, enabled = own.bound && !working) { Text("解除本机绑定") }
    }
    if (confirmUnbind) AlertDialog(onDismissRequest = { confirmUnbind = false }, title = { Text("解除微信绑定") }, text = { Text("停止当前微信任务，移除本机令牌、工具授权和接收记录。若要撤销微信端的授权，还需到微信管理绑定。") },
        confirmButton = { TextButton(onClick = { runCatching { WeixinGatewayController.unbind(context, connectionId) }.onFailure { notice = "移除绑定未完成，请重试。" }; confirmUnbind = false }) { Text("解除绑定") } },
        dismissButton = { TextButton(onClick = { confirmUnbind = false }) { Text("取消") } })
}
