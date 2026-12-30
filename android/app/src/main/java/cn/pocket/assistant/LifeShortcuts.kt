package cn.pocket.assistant

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun LifeShortcuts(open: (String) -> Unit, draft: (String) -> Unit) {
    var panel by remember { mutableStateOf<TravelPanel?>(null) }
    panel?.let { TravelDialog(it) { panel = null } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        LifeEntry("地图与出行", "地点搜索、路线规划和铁路车次", Icons.Outlined.Directions) { panel = TravelPanel.Map }
        LifeEntry("城市天气", "在中国天气网查看预报", Icons.Outlined.Cloud) { panel = TravelPanel.Weather }
        LifeEntry("智能家居", "打开遥控器，管理电视和空调", Icons.Outlined.Home) { open("home") }
        Text("交给胖嘟", style = MaterialTheme.typography.titleMedium)
        Text("选择后填入聊天草稿，确认内容再发送。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        LifeEntry("商品比价", "比较同款商品的优惠、运费和到手价", Icons.Outlined.ShoppingCart) {
            draft("请按相同规格、数量比较以下商品，列出折扣、运费和到手价。缺少价格或优惠条件时请先问我。")
        }
        LifeEntry("待取快递", "查看已授权通知和短信中的取件码", Icons.Outlined.LocalShipping) {
            draft("请查看本机待取快递，按驿站整理取件码。")
        }
        LifeEntry("本月账本", "统计本机已授权通知中的支出", Icons.Outlined.ReceiptLong) {
            draft("请统计本机账本本月支出，按类别汇总，并和上月对比。")
        }
        Text("管理", style = MaterialTheme.typography.titleMedium)
        LifeEntry("生活服务接口", "管理可用服务和平台连接", Icons.Outlined.Link) { open("affiliate") }
        LifeEntry("生活数据授权", "查看和管理授权记录", Icons.Outlined.Security) { open("privacy") }
    }
}

private enum class TravelPanel { Map, Weather }

@Composable
private fun TravelDialog(panel: TravelPanel, dismiss: () -> Unit) {
    val context = LocalContext.current
    // Deliberately not saveable. Close the dialog to discard all typed places.
    var start by remember { mutableStateOf("") }
    var destination by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf(TravelMode.Transit) }
    var error by remember { mutableStateOf("") }
    val map = panel == TravelPanel.Map
    val forecast = TravelLinks.forecast(destination)
    val valid = TravelLinks.valid(destination)
    val identical = valid && start.trim() == destination.trim()
    val canRoute = valid && TravelLinks.valid(start) && !identical
    fun launch(url: String, baiduApp: Boolean = false) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            if (baiduApp) setPackage("com.baidu.BaiduMap")
        }
        error = if (runCatching { context.startActivity(intent) }.isSuccess) ""
            else if (baiduApp) "无法打开百度地图应用，请选择网页版。"
            else "无法打开页面，请确认已安装可用的浏览器。"
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(if (map) "地图与出行" else "城市天气") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(destination, { if (it.length <= 100) { destination = it; error = "" } },
                    Modifier.fillMaxWidth(), singleLine = true, label = { Text(if (map) "目的地" else "城市名称") })
                if (map) {
                    Button({ launch(TravelLinks.place(destination)) }, Modifier.fillMaxWidth(), enabled = valid) {
                        Text("在高德地图搜索目的地")
                    }
                    HorizontalDivider()
                    OutlinedTextField(start, { if (it.length <= 100) { start = it; error = "" } },
                        Modifier.fillMaxWidth(), singleLine = true, label = { Text("出发地") }, isError = identical)
                    Text(if (identical) "出发地和目的地相同，请重新填写。" else "填写起点和终点时，带上城市名更准确。",
                        style = MaterialTheme.typography.bodySmall)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TravelMode.entries.forEach { item ->
                            FilterChip(mode == item, { mode = item }, label = { Text(item.label) })
                        }
                    }
                    OutlinedButton({ launch(TravelLinks.route(start, destination, mode, true), true) },
                        Modifier.fillMaxWidth(), enabled = canRoute) { Text("百度地图应用查路线") }
                    TextButton({ launch(TravelLinks.route(start, destination, mode, false)) },
                        Modifier.fillMaxWidth(), enabled = canRoute) { Text("在百度地图网页版查看") }
                    HorizontalDivider()
                    TextButton({ launch(TravelLinks.train) }, Modifier.fillMaxWidth()) { Text("铁路 12306 · 查车次和余票") }
                    Text("地图只接收所选查询的地点。车站和日期请在 12306 页面填写。", style = MaterialTheme.typography.bodySmall)
                } else {
                    if (destination.isNotBlank() && forecast == null)
                        Text("本机没有这座城市的直达链接，请到中国天气网选择城市或区县。")
                    if (forecast != null)
                        Button({ launch(forecast) }, Modifier.fillMaxWidth()) { Text("查看" + destination.trim() + "天气") }
                    OutlinedButton({ launch(TravelLinks.weatherCities) }, Modifier.fillMaxWidth()) { Text("中国天气网 · 选择城市") }
                    Text("预报和更新时间以中国天气网为准。", style = MaterialTheme.typography.bodySmall)
                }
                Text("点击后打开外部服务。胖嘟不读取定位，关闭后清除本页输入。", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton({ start = ""; destination = ""; error = ""; mode = TravelMode.Transit },
                enabled = start.isNotEmpty() || destination.isNotEmpty() || error.isNotEmpty()) { Text("清空输入") }
        },
        confirmButton = { TextButton(dismiss) { Text("关闭") } }
    )
}

@Composable
private fun LifeEntry(title: String, detail: String, icon: ImageVector, onTap: () -> Unit) {
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(Modifier.fillMaxWidth().clickable(onClick = onTap).padding(14.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.Outlined.ChevronRight, null, Modifier.size(17.dp))
        }
    }
}
