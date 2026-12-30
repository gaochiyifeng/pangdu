package cn.pocket.assistant.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.pocket.assistant.AssistantViewModel
import cn.pocket.assistant.auth.external.ExternalAccount
import cn.pocket.assistant.auth.external.ExternalAccountStore
import cn.pocket.assistant.auth.external.OpenRouterGrant
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * T10-09 & T70-18: Pangdu Official Account Store, Client & E2EE Cloud Sync Crypto.
 */
data class PangduSession(
    val email: String = "",
    val nickname: String = "",
    val accessToken: String = "",
    val refreshToken: String = "",
    val syncProjects: Boolean = true,
    val syncMemories: Boolean = true,
    val syncSettings: Boolean = true,
    val lastSyncedAt: Long = 0L
) {
    val loggedIn: Boolean get() = accessToken.isNotBlank() && email.isNotBlank()
}

object PangduCloudCrypto {
    /**
     * T70-18: Client-side PBKDF2-HMAC-SHA256 + AES-256-GCM encryption before any cloud sync upload.
     * The server only ever receives opaque ciphertext.
     */
    fun encryptWithPassword(plaintext: String, password: String, emailSalt: String): String {
        val salt = ("pangdu_sync_v1:" + emailSalt.lowercase().trim()).toByteArray(Charsets.UTF_8)
        val spec = PBEKeySpec(password.toCharArray(), salt, 60_000, 256)
        val keyBytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        val secretKey = SecretKeySpec(keyBytes, "AES")
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
        val cipherBytes = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = iv + cipherBytes
        return java.util.Base64.getEncoder().encodeToString(combined)
    }

    fun decryptWithPassword(cipherBase64: String, password: String, emailSalt: String): String {
        val combined = java.util.Base64.getDecoder().decode(cipherBase64.trim())
        require(combined.size > 12) { "密文长度无效" }
        val iv = combined.copyOfRange(0, 12)
        val cipherBytes = combined.copyOfRange(12, combined.size)
        val salt = ("pangdu_sync_v1:" + emailSalt.lowercase().trim()).toByteArray(Charsets.UTF_8)
        val spec = PBEKeySpec(password.toCharArray(), salt, 60_000, 256)
        val keyBytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        val secretKey = SecretKeySpec(keyBytes, "AES")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
        return String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
    }
}

class PangduAccountStore(private val context: Context) {
    private val file = File(context.noBackupFilesDir, "pangdu-account.bin")

    fun load(): PangduSession = runCatching {
        if (!file.isFile) return PangduSession()
        val raw = file.readBytes()
        if (raw.size <= 12) return PangduSession()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, raw.copyOfRange(0, 12)))
        val json = JSONObject(String(cipher.doFinal(raw.copyOfRange(12, raw.size)), Charsets.UTF_8))
        PangduSession(
            email = json.optString("email", ""),
            nickname = json.optString("nickname", ""),
            accessToken = json.optString("access", ""),
            refreshToken = json.optString("refresh", ""),
            syncProjects = json.optBoolean("syncProjects", true),
            syncMemories = json.optBoolean("syncMemories", true),
            syncSettings = json.optBoolean("syncSettings", true),
            lastSyncedAt = json.optLong("lastSyncedAt", 0L)
        )
    }.getOrDefault(PangduSession())

    fun save(session: PangduSession) {
        runCatching {
            val json = JSONObject().apply {
                put("email", session.email)
                put("nickname", session.nickname)
                put("access", session.accessToken)
                put("refresh", session.refreshToken)
                put("syncProjects", session.syncProjects)
                put("syncMemories", session.syncMemories)
                put("syncSettings", session.syncSettings)
                put("lastSyncedAt", session.lastSyncedAt)
            }.toString().toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            file.writeBytes(cipher.iv + cipher.doFinal(json))
        }
    }

    fun clear() {
        runCatching { if (file.exists()) file.delete() }
    }

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    companion object {
        private const val KEY_ALIAS = "pangdu_official_account_v1"
    }
}

class PangduAccountClient(
    private val baseUrl: String = "https://portal.example.com/api/v1"
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    fun sendCode(email: String, purpose: String = "register"): Result<String> = runCatching {
        val body = JSONObject().put("email", email.trim()).put("purpose", purpose).toString().toRequestBody(jsonType)
        val req = Request.Builder().url("$baseUrl/auth/code").post(body).build()
        http.newCall(req).execute().use { resp ->
            val obj = JSONObject(resp.body?.string().orEmpty().ifBlank { "{}" })
            if (!resp.isSuccessful) error(translateError(obj.optString("detail", obj.optString("error", "发送失败"))))
            "验证码已发送（有效期 15 分钟）"
        }
    }

    fun register(email: String, code: String, password: String, nickname: String): Result<PangduSession> = runCatching {
        val body = JSONObject()
            .put("email", email.trim())
            .put("code", code.trim())
            .put("password", password)
            .put("nickname", nickname.trim())
            .toString().toRequestBody(jsonType)
        val req = Request.Builder().url("$baseUrl/auth/register").post(body).build()
        http.newCall(req).execute().use { resp ->
            val obj = JSONObject(resp.body?.string().orEmpty().ifBlank { "{}" })
            if (!resp.isSuccessful) error(translateError(obj.optString("detail", obj.optString("error", "注册失败"))))
            val user = obj.optJSONObject("user") ?: JSONObject()
            PangduSession(
                email = user.optString("email", email.trim()),
                nickname = user.optString("nickname", nickname.trim()),
                accessToken = obj.optString("access", ""),
                refreshToken = obj.optString("refresh", "")
            )
        }
    }

    fun login(email: String, password: String): Result<PangduSession> = runCatching {
        val body = JSONObject()
            .put("email", email.trim())
            .put("password", password)
            .toString().toRequestBody(jsonType)
        val req = Request.Builder().url("$baseUrl/auth/login").post(body).build()
        http.newCall(req).execute().use { resp ->
            val obj = JSONObject(resp.body?.string().orEmpty().ifBlank { "{}" })
            if (!resp.isSuccessful) error(translateError(obj.optString("detail", obj.optString("error", "登录失败"))))
            val user = obj.optJSONObject("user") ?: JSONObject()
            PangduSession(
                email = user.optString("email", email.trim()),
                nickname = user.optString("nickname", ""),
                accessToken = obj.optString("access", ""),
                refreshToken = obj.optString("refresh", "")
            )
        }
    }

    fun refresh(current: PangduSession): Result<PangduSession> = runCatching {
        val body = JSONObject().put("refresh", current.refreshToken).toString().toRequestBody(jsonType)
        val req = Request.Builder().url("$baseUrl/auth/refresh").post(body).build()
        http.newCall(req).execute().use { resp ->
            val obj = JSONObject(resp.body?.string().orEmpty().ifBlank { "{}" })
            if (!resp.isSuccessful) error("会话已过期，请重新登录")
            current.copy(
                accessToken = obj.optString("access", ""),
                refreshToken = obj.optString("refresh", "")
            )
        }
    }

    companion object {
        fun translateError(code: String): String = when (code) {
            "invalid_email" -> "邮箱格式不正确"
            "cooldown" -> "发送太频繁，请稍候再试"
            "rate_limited" -> "操作过于频繁，请稍后再试"
            "mail_failed" -> "邮件服务暂未发信（需管理员配置 SMTP 授权码）"
            "code_invalid" -> "验证码不正确"
            "code_expired" -> "验证码已过期，请重新获取"
            "too_many_attempts" -> "验证码错误次数过多，已作废"
            "email_taken" -> "该邮箱已注册，请直接登录"
            "weak_password" -> "密码至少 8 位且需包含字母和数字"
            "bad_credentials" -> "邮箱或密码不正确"
            "disabled" -> "账号已被禁用"
            else -> code.ifBlank { "请求失败，请检查网络" }
        }
    }
}

/** Official model connections remain separate from the optional Pangdu website account. */
@Composable
fun PangduAccountScreen(vm: AssistantViewModel, openVendor: (String, String?) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val accountStore = remember { PangduAccountStore(context) }
    val externalStore = remember { ExternalAccountStore(context) }
    val client = remember { PangduAccountClient() }

    var session by remember { mutableStateOf(accountStore.load()) }
    var externalAccounts by remember { mutableStateOf<List<ExternalAccount>>(emptyList()) }
    var historyError by remember { mutableStateOf(false) }
    var historyLoaded by remember { mutableStateOf(false) }
    var removeId by remember { mutableStateOf<String?>(null) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        val records = withContext(Dispatchers.IO) { externalStore.readAccounts() }
        historyError = records.isFailure
        externalAccounts = records.getOrDefault(emptyList())
        historyLoaded = true
    }

    var mode by remember { mutableStateOf("login") } // "login" | "register"
    var email by remember { mutableStateOf(session.email) }
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var nickname by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf("") }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = tab == 0, onClick = { tab = 0 }, label = { Text("胖嘟账号") })
            FilterChip(selected = tab == 1, onClick = { tab = 1 }, label = { Text("接入模型") })
            FilterChip(selected = tab == 2, onClick = { tab = 2 }, label = { Text("我的连接") })
        }

        if (statusMsg.isNotBlank()) {
            Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                Text(statusMsg, Modifier.padding(10.dp), fontSize = 12.sp)
            }
        }

        when (tab) {
            0 -> {
                Text("胖嘟官网账号（可选）", style = MaterialTheme.typography.titleMedium)
                Text("本机聊天和电脑工具无需登录。模型授权请到「接入模型」。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

                if (session.loggedIn) {
                    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerLow, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("已登录：${session.nickname.ifBlank { session.email }}", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                            Text("邮箱：${session.email}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            HorizontalDivider()
                            Text("本版未启用云同步，请保留本机数据。", fontSize = 12.sp)
                            Row {
                                OutlinedButton(onClick = {
                                    accountStore.clear()
                                    session = PangduSession()
                                    statusMsg = "已退出胖嘟账号，本机数据全部保留。"
                                }) { Text("退出登录") }
                            }
                        }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = mode == "login", onClick = { mode = "login" }, label = { Text("登录") })
                        FilterChip(selected = mode == "register", onClick = { mode = "register" }, label = { Text("注册新账号") })
                    }
                    OutlinedTextField(email, { email = it }, label = { Text("邮箱地址") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    if (mode == "register") {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(code, { code = it }, label = { Text("6位邮箱验证码") }, singleLine = true, modifier = Modifier.weight(1f))
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        val res = withContext(Dispatchers.IO) { client.sendCode(email, "register") }
                                        statusMsg = res.fold(onSuccess = { it }, onFailure = { it.message ?: "发送失败" })
                                        busy = false
                                    }
                                },
                                enabled = !busy && email.contains("@")
                            ) { Text("获取验证码") }
                        }
                        OutlinedTextField(nickname, { nickname = it }, label = { Text("昵称（可选）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                    OutlinedTextField(
                        password, { password = it },
                        label = { Text("密码（至少8位，含字母和数字）") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = {
                            scope.launch {
                                busy = true
                                val res = withContext(Dispatchers.IO) {
                                    if (mode == "register") client.register(email, code, password, nickname)
                                    else client.login(email, password)
                                }
                                res.fold(
                                    onSuccess = { s ->
                                        session = s
                                        accountStore.save(s)
                                        statusMsg = "登录成功！欢迎你，${s.nickname.ifBlank { s.email }}"
                                    },
                                    onFailure = { e -> statusMsg = e.message ?: "操作失败" }
                                )
                                busy = false
                            }
                        },
                        enabled = !busy && email.contains("@") && password.length >= 8 && (mode == "login" || code.length >= 4),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (mode == "register") "注册并登录" else "登录")
                    }
                }
            }

            1 -> {
                OpenRouterAccess(vm, openVendor)
                HorizontalDivider()
                Text("使用 API Key", style = MaterialTheme.typography.titleMedium)
                Text("直连官方或填写自己的中转站。ChatGPT、Claude、Gemini 和 xAI 的订阅登录暂未接入。", fontSize = 12.sp)
                listOf("openai", "anthropic", "gemini", "grok", "openrouter").forEach { vendor ->
                    val name = cn.pocket.assistant.manufacturers.first { it.id == vendor }.name
                    OutlinedButton(onClick = { openVendor(vendor, null) }, modifier = Modifier.fillMaxWidth()) {
                        Text("$name · API Key")
                    }
                }
            }
            2 -> {
                Text("本机模型连接", style = MaterialTheme.typography.titleMedium)
                if (!historyLoaded) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (historyError) Text("历史账号无法读取，已保留原文件。", color = MaterialTheme.colorScheme.error)
                val legacy = externalAccounts.associateBy { it.id }
                val savedById = vm.data.connections.associateBy { it.connection.id }
                val ids = savedById.keys + legacy.keys
                if (ids.isEmpty() && historyLoaded && !historyError) Text("还没有模型连接。", fontSize = 13.sp)
                ids.forEach { id ->
                    val saved = savedById[id]
                    val vendor = saved?.connection?.platformId
                    val old = id in legacy || id.startsWith("ext_")
                    val active = vm.data.selectedConnection == id
                    val ready = saved?.ready == true
                    val label = saved?.connection?.name ?: legacy.getValue(id).accountName
                    Surface(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth(),
                        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(label, fontWeight = FontWeight.SemiBold)
                            Text(when {
                                old && !ready -> "旧版凭据，授权状态未核实。请重新接入。"
                                ready -> if (active) "当前聊天正在使用" else "已验证 · " + saved!!.models.size + " 个型号"
                                else -> "待测试 · 通过后加入模型库"
                            }, fontSize = 12.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (ready && !active) TextButton(enabled = !vm.busy && !vm.connectionBusy,
                                    onClick = { vm.select(id, saved?.verifiedModel) }) { Text("用于当前聊天") }
                                if (!old && vendor != null && cn.pocket.assistant.manufacturers.any { it.id == vendor }) {
                                    TextButton(onClick = { openVendor(vendor, id) }) { Text(if (ready) "配置" else "去测试") }
                                }
                                TextButton(onClick = { removeId = id }, enabled = historyLoaded && !busy &&
                                    (!old || !historyError)) { Text("移除", color = MaterialTheme.colorScheme.error) }
                            }
                        }
                    }
                }
            }
        }
    }
    removeId?.let { id ->
        val name = vm.data.connections.find { it.connection.id == id }?.connection?.name
            ?: externalAccounts.find { it.id == id }?.accountName ?: "此连接"
        AlertDialog(
            onDismissRequest = { if (!busy) removeId = null },
            title = { Text("从本机移除“$name”？") },
            text = { Text("将删除此连接和对应的旧版本机凭据，相关对话保留为只读。若要撤销上游密钥，请到对应平台操作。") },
            dismissButton = { TextButton(enabled = !busy, onClick = { removeId = null }) { Text("取消") } },
            confirmButton = { TextButton(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    try {
                        statusMsg = when {
                            !vm.forgetLocalConnection(id) -> "连接正在使用或保存失败，请核对后重试。"
                            externalAccounts.none { it.id == id } -> "已移除本机连接。"
                            withContext(Dispatchers.IO) { externalStore.removeConfirmed(id) }.isFailure ->
                                "模型连接已移除，旧版凭据清理失败。请重试。"
                            else -> {
                                externalAccounts = externalAccounts.filterNot { it.id == id }
                                "已移除本机连接和旧版凭据。"
                            }
                        }
                    } finally { busy = false; removeId = null }
                }
            }) { Text("确认移除") } }
        )
    }
}

/** Keep both the verifier and the code out of saved state, deep links and the VM chat draft. */
@Composable
internal fun OpenRouterAccess(
    vm: AssistantViewModel,
    openVendor: (String, String?) -> Unit,
    create: () -> OpenRouterGrant = { OpenRouterGrant() },
    launchBrowser: ((String) -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var grant by remember { mutableStateOf<OpenRouterGrant?>(null) }
    var input by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    Text("OpenRouter 授权", style = MaterialTheme.typography.titleMedium)
    Text("在浏览器中确认授权，把一次性授权码带回胖嘟。密钥只用于 OpenRouter 官方接口。", fontSize = 12.sp)
    if (notice.isNotBlank()) Text(notice, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
    Button(enabled = !pending && !vm.connectionBusy, modifier = Modifier.fillMaxWidth().testTag("or-begin"), onClick = {
        notice = ""
        input = ""
        try {
            val next = create()
            if (launchBrowser != null) launchBrowser(next.authorizationUrl)
            else context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(next.authorizationUrl)))
            grant = next
        } catch (_: Exception) { grant = null; notice = "无法打开授权页面，请检查浏览器后重试。" }
    }) { Text(if (pending) "正在验证授权…" else "用 OpenRouter 账号授权") }
    grant?.let { session ->
        fun cancel() { if (!pending) { grant = null; input = "" } }
        AlertDialog(
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            onDismissRequest = ::cancel,
            title = { Text("完成 OpenRouter 授权") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("请在 10 分钟内输入本次授权码。请勿输入网址、账号密码或 API Key。", fontSize = 13.sp)
                    OutlinedTextField(value = input, onValueChange = { input = it.take(1025) },
                        modifier = Modifier.fillMaxWidth().testTag("or-code"), singleLine = true,
                        label = { Text("一次性授权码") }, enabled = !pending,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    Text("保存后可选择型号。发起模型测试可能计费。", fontSize = 12.sp)
                }
            },
            dismissButton = { TextButton(onClick = ::cancel, enabled = !pending) { Text("取消") } },
            confirmButton = { Button(enabled = !pending && !vm.connectionBusy && input.isNotBlank() && input.length <= 1024,
                modifier = Modifier.testTag("or-submit"), onClick = {
                    val submitted = input.trim()
                    input = ""
                    pending = true
                    scope.launch {
                        try {
                            val key = session.exchange(submitted)
                            val id = vm.saveOpenRouterGrant(key)
                            if (id == null) notice = "保存未完成，请核对本机连接和 OpenRouter 密钥列表。"
                            else openVendor("openrouter", id)
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { notice = "授权未完成，请重新授权并使用本次返回的有效授权码。" }
                        finally { pending = false; grant = null }
                    }
                }) { Text(if (pending) "验证中…" else "验证并保存") } }
        )
    }
}
