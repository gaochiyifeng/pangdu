package cn.pocket.assistant.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.pocket.assistant.pet.PetPreferences

/**
 * T70-02: First-run 3-step Onboarding Guide:
 * Step 1: Connect a model (or skip for now)
 * Step 2: Confirm companion mascot (胖嘟狗)
 * Step 3: Choose whether to enable phone control (with clear permission explanation)
 */
@Composable
fun OnboardingDialog(
    hasReadyModel: Boolean,
    toolsEnabled: Boolean,
    onOpenConnections: () -> Unit,
    onOpenPermissions: () -> Unit,
    onSetPhoneControl: (Boolean) -> Unit,
    onFinish: () -> Unit
) {
    val context = LocalContext.current
    val petPrefs = remember { PetPreferences(context) }
    var step by remember { mutableIntStateOf(1) }
    var selectedChar by remember { mutableStateOf(petPrefs.characterId) }
    var wantControl by remember { mutableStateOf(toolsEnabled) }

    AlertDialog(
        onDismissRequest = {
            petPrefs.onboardingDone = true
            onFinish()
        },
        title = {
            Text(
                when (step) {
                    1 -> "欢迎使用胖嘟 · 1/3"
                    2 -> "选择陪伴形象 · 2/3"
                    else -> "手机控制权限 · 3/3"
                },
                style = MaterialTheme.typography.titleMedium
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (step) {
                    1 -> {
                        val readiness = remember(hasReadyModel) { AiSetupGuide.inspectLocalReadiness(context, hasReadyModel) }
                        var setupUriInput by remember { mutableStateOf("") }
                        var setupStatus by remember { mutableStateOf<String?>(null) }
                        Text(
                            if (readiness.openSourceMode) {
                                "胖嘟开源纯框架默认不内置任何个人服务器或 API。接上你自己的 LLM API Key 后，即可启用 AI 工作台与引导配置；跨网远控可直接粘贴自建服务器链接或使用 Tailscale 直连。"
                            } else {
                                "用厂商提供的 API Key 或兼容中转站连接模型。测试会发送一条简短消息，可能产生费用。测试通过后就能在聊天中选择模型。"
                            },
                            fontSize = 12.5.sp
                        )
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    if (hasReadyModel) "✓ 已检测到可用模型连接" else "尚未配置模型连接（可随时在设置中配置）",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = if (hasReadyModel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                OutlinedButton(
                                    onClick = {
                                        petPrefs.onboardingDone = true
                                        onFinish()
                                        onOpenConnections()
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(if (hasReadyModel) "管理我的模型连接" else "现在去连接模型 API")
                                }
                                if (!readiness.hasSelfHostedServer) {
                                    OutlinedTextField(
                                        value = setupUriInput,
                                        onValueChange = { setupUriInput = it },
                                        label = { Text("可选：粘贴自建服务器 pangdu://setup?... 链接", fontSize = 11.sp) },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    if (setupUriInput.trim().startsWith("pangdu://setup?", ignoreCase = true)) {
                                        FilledTonalButton(
                                            onClick = {
                                                runCatching { cn.pocket.assistant.pc.RelayPoolStore.importSetupUri(context, setupUriInput) }
                                                    .onSuccess {
                                                        setupStatus = "✓ 已导入自建节点：${it.name}"
                                                        setupUriInput = ""
                                                    }
                                                    .onFailure { setupStatus = "导入失败：${it.message}" }
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        ) { Text("⚡ 一键导入自建服务器", fontSize = 12.sp) }
                                    }
                                    setupStatus?.let { msg ->
                                        Text(msg, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.primary)
                                    }
                                }
                            }
                        }
                    }

                    2 -> {
                        Text("选择形象后，聊天头像和桌面宠物会同步更新。", fontSize = 12.sp)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("dog" to "胖嘟狗")
                                .forEach { (id, name) ->
                                val picked = selectedChar == id
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = if (picked) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                                    border = BorderStroke(if (picked) 2.dp else 1.dp, if (picked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
                                    modifier = Modifier
                                        .weight(1f)
                                        .clickable {
                                            selectedChar = id
                                            petPrefs.characterId = id
                                        }
                                ) {
                                    Column(
                                        Modifier.padding(8.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Image(
                                            painter = painterResource(PetPreferences.avatarResId(id)),
                                            contentDescription = name,
                                            modifier = Modifier.size(68.dp)
                                        )
                                        Text(name, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                        Text(
                                            "机甲萌犬",
                                            fontSize = 10.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }

                    else -> {
                        Text(
                            "胖嘟可以在独立后台虚拟屏中帮你比价、查快递、操作已授权应用，同时严格遵守安全铁律：绝不点支付、绝不替你下单确认付款。",
                            fontSize = 12.sp
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("开启手机控制与工具调用", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                Text("需要无障碍权限与无线调试后台助手；关闭时仅作纯粹聊天助手", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(checked = wantControl, onCheckedChange = {
                                wantControl = it
                                onSetPhoneControl(it)
                            })
                        }
                        if (wantControl) {
                            OutlinedButton(
                                onClick = {
                                    petPrefs.onboardingDone = true
                                    onFinish()
                                    onOpenPermissions()
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("去能力检查页配置权限")
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                if (step < 3) {
                    step++
                } else {
                    petPrefs.onboardingDone = true
                    onFinish()
                }
            }) {
                Text(if (step < 3) "下一步" else "开始使用胖嘟")
            }
        },
        dismissButton = {
            if (step > 1) {
                TextButton(onClick = { step-- }) { Text("上一步") }
            } else {
                TextButton(onClick = {
                    petPrefs.onboardingDone = true
                    onFinish()
                }) { Text("跳过引导") }
            }
        }
    )
}

/**
 * T70-08: System Share Entry Choice Dialog when text/link/image is shared from another app into Pangdu.
 */
@Composable
fun ShareEntryDialog(
    sharedText: String,
    onAskPangdu: (String) -> Unit,
    onComparePrice: (String) -> Unit,
    onSaveToLibrary: (String) -> Unit,
    onSaveToMemory: (String) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("收到分享内容 · 请选择操作") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Text(sharedText.take(240), Modifier.padding(10.dp), fontSize = 12.sp, maxLines = 4)
                }
                Button(onClick = { onAskPangdu(sharedText) }, modifier = Modifier.fillMaxWidth()) {
                    Text("交给胖嘟分析 / 提问")
                }
                OutlinedButton(onClick = { onComparePrice(sharedText) }, modifier = Modifier.fillMaxWidth()) {
                    Text("商品查券与比价")
                }
                OutlinedButton(onClick = { onSaveToLibrary(sharedText) }, modifier = Modifier.fillMaxWidth()) {
                    Text("存入本机资料库")
                }
                OutlinedButton(onClick = { onSaveToMemory(sharedText) }, modifier = Modifier.fillMaxWidth()) {
                    Text("让胖嘟记住")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
