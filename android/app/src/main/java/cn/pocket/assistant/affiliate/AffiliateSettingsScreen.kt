package cn.pocket.assistant.affiliate

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * T09-02 “接口接入”设置页：每家平台一张卡片，用户填自己的 Key，App 负责测通。
 * 没填时功能按 [AffiliatePlatform.fallback] 自动降级；密钥只存本机加密文件。
 */
@Composable
fun AffiliateSettingsScreen() {
    val context = LocalContext.current.applicationContext
    val registry = remember(context) { AffiliateRegistry.get(context) }
    val privacy = remember(context) { cn.pocket.assistant.privacy.PrivacyCenter.get(context) }
    val scope = rememberCoroutineScope()

    var draft by remember { mutableStateOf(registry.all()) }
    var expanded by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<Map<String, ProbeOutcome>>(emptyMap()) }

    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("接口接入", style = MaterialTheme.typography.titleMedium)
        Text(
            "这些 Key 由你自己在官方控制台申请，胖嘟只存在本机加密文件里，不上传、不写日志。没接入的平台会自动降级，不影响聊天和其他功能。",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        AffiliatePlatform.entries.forEach { platform ->
            val fields = draft[platform.id].orEmpty()
            val ready = AffiliateCredentials.isReady(platform, fields)
            val outcome = results[platform.id]
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(platform.title, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        Text(
                            if (ready) "已接入" else "未接入",
                            fontSize = 11.sp,
                            color = if (ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(platform.purpose, fontSize = 12.sp)
                    Text("没填时：${platform.fallback}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

                    TextButton(
                        onClick = { expanded = if (expanded == platform.id) null else platform.id },
                        contentPadding = PaddingValues(0.dp)
                    ) { Text(if (expanded == platform.id) "收起「怎么申请」" else "怎么申请", fontSize = 12.sp) }
                    if (expanded == platform.id) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            platform.howTo.forEachIndexed { i, step ->
                                Text("${i + 1}. $step", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(
                                onClick = { runCatching { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(platform.docsUrl)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) } },
                                contentPadding = PaddingValues(0.dp)
                            ) { Text("打开官方文档", fontSize = 11.sp) }
                        }
                    }

                    platform.fields.forEach { field ->
                        val value = fields[field.key].orEmpty()
                        OutlinedTextField(
                            value = value,
                            onValueChange = { v ->
                                draft = draft + (platform.id to (fields + (field.key to v.trim())))
                                results = results - platform.id
                            },
                            label = { Text(field.label, fontSize = 12.sp) },
                            placeholder = if (field.hint.isBlank()) null else ({ Text(field.hint, fontSize = 11.sp) }),
                            singleLine = true,
                            visualTransformation = if (field.secret) PasswordVisualTransformation() else VisualTransformation.None,
                            keyboardOptions = KeyboardOptions(keyboardType = if (field.secret) KeyboardType.Password else KeyboardType.Text),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(
                            enabled = testing != platform.id,
                            onClick = {
                                val snapshot = fields
                                testing = platform.id
                                scope.launch {
                                    registry.save(platform, snapshot)
                                    val result = withContext(Dispatchers.IO) {
                                        AffiliateProbeRunner.probe(platform, snapshot, limiter = privacy.limiter)
                                    }
                                    results = results + (platform.id to result)
                                    testing = null
                                }
                            }
                        ) { Text(if (testing == platform.id) "测试中…" else "测试连接", fontSize = 12.sp) }
                        TextButton(onClick = {
                            registry.clear(platform)
                            draft = draft - platform.id
                            results = results - platform.id
                        }) { Text("清除", fontSize = 12.sp) }
                    }

                    outcome?.let {
                        Text(
                            it.message,
                            fontSize = 11.sp,
                            color = if (it.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        Text(
            "密钥只保存在本机的加密文件里（AndroidKeyStore）。换机或清除数据后需要重新填写。",
            fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(24.dp))
    }
}
