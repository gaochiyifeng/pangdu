package cn.pocket.assistant.pc

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** Shared by the computer list and the desktop picker. Neither entry initiates login. */
@Composable
internal fun ComputerSetup(
    vm: ComputerSession,
    desktop: Boolean,
    scan: () -> Unit,
    gallery: () -> Unit,
    pair: () -> Unit,
    manual: () -> Unit
) {
    val theme = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("pc-setup"),
        shape = RoundedCornerShape(22.dp),
        color = theme.surfaceContainerLow
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(if (vm.computers.isEmpty()) "首次连接" else "添加电脑",
                style = MaterialTheme.typography.titleMedium)
            Text("手机和电脑连同一 Wi-Fi / 热点，或跨网（4G/5G）直接打开电脑端「胖嘟连接助手」，无需配置 OpenSSH。",
                style = MaterialTheme.typography.bodySmall, color = theme.onSurfaceVariant,
                modifier = Modifier.testTag("pc-setup-check"))
            if (desktop) Text("在电脑助手打开「共享桌面」，选好显示器，等待手机连接。",
                style = MaterialTheme.typography.bodySmall, color = theme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(scan, Modifier.weight(1f).testTag("pc-scan"), contentPadding = PaddingValues(10.dp)) {
                    Text("实时扫码添加")
                }
                FilledTonalButton(pair, Modifier.weight(1f).testTag("pc-pair"), contentPadding = PaddingValues(10.dp)) {
                    Text("免配置配对")
                }
            }
            Text("扫电脑端「免配置扫码配对」里的二维码即可完成绑定，支持同网、热点与 4G/5G 跨网加密中继。",
                style = MaterialTheme.typography.bodySmall, color = theme.onSurfaceVariant,
                modifier = Modifier.testTag("pc-setup-bookmark"))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(gallery, Modifier.weight(1f).testTag("pc-gallery")) { Text("相册识别") }
                TextButton(manual, Modifier.weight(1f).testTag("pc-manual")) { Text("手动添加") }
            }
            HorizontalDivider()
            DeviceCodePanel(vm)
        }
    }
}

@Composable
internal fun PhonePairingGuide(scan: () -> Unit, gallery: () -> Unit) {
    Text("免配置扫码配对", style = MaterialTheme.typography.headlineSmall,
        modifier = Modifier.testTag("pc-pair-guide"))
    SetupStep("1", "打开 Windows 胖嘟连接助手",
        "无需安装 OpenSSH，无需管理员权限或密码。支持同一 Wi-Fi、手机热点，也支持 4G/5G 跨网加密中继。")
    SetupStep("2", "在电脑点「免配置扫码配对」",
        "电脑端会自动生成 5 分钟有效的一次性配对二维码，直接对准实时扫码即可（无需拍照）。")
    SetupStep("3", "在电脑上点「批准配对」",
        "核对电脑端与手机端显示的手机编号一致后点批准，以后同网、热点、跨网都能一键直连。")
    Button(scan, Modifier.fillMaxWidth().testTag("pc-pair-scan")) { Text("打开实时扫码") }
    OutlinedButton(gallery, Modifier.fillMaxWidth().testTag("pc-pair-gallery")) { Text("从相册选择配对码") }
    Text("端到端加密（ECDH + AES-GCM），中继仅转发密文，共享桌面仍需每次核对六位码。",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun SetupStep(index: String, title: String, description: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
            Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
                Text(index, style = MaterialTheme.typography.labelLarge)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(description, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun PairedConnectionTools(pc: Computer, vm: ComputerSession, presence: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("pc-paired-tools"),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.secondaryContainer
    ) {
        val discover: @Composable () -> Unit = {
            LanDiscoveryButton(pc) { next ->
                if (vm.selected == pc && !vm.connected && !vm.starting && next.fingerprint == pc.fingerprint) {
                    vm.remember(next)
                    vm.status = "已更新地址，请确认后连接"
                }
            }
        }
        BoxWithConstraints(Modifier.padding(horizontal = 12.dp, vertical = 2.dp)) {
            val compact = maxWidth >= 290.dp * LocalDensity.current.fontScale && !vm.refreshEnabled(pc)
            val discoveryWidth = maxWidth * .46f
            if (compact) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("已配对", style = MaterialTheme.typography.titleSmall)
                    Box(Modifier.weight(1f).padding(start = 8.dp)) { presence() }
                    Column(Modifier.widthIn(max = discoveryWidth)) { discover() }
                }
            } else {
                Column {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("已配对", style = MaterialTheme.typography.titleSmall)
                        Box(Modifier.weight(1f).padding(start = 8.dp)) { presence() }
                    }
                    discover()
                }
            }
        }
    }
}
