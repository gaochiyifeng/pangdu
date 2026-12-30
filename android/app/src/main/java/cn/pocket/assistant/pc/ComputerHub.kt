package cn.pocket.assistant.pc

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class ComputerTool(val title:String,val tag:String) {
    AI("AI 智能体","pc-ai"), TERMINAL("SSH 终端","pc-terminal"),
    FILES("文件互传","pc-files"), DESKTOP("远程桌面","desktop-open")
}

// Lives outside the loading/console branch. No password is persisted.
internal class ComputerForm(visit:AgentVisit?, fromChat:AgentSpec?, val slot:Int=1) {
    init { requireAgentSlot(slot); require(visit==null || visit.slot==slot) }
    var tool by mutableStateOf(if(slot==2 || visit!=null || fromChat!=null) ComputerTool.AI else ComputerTool.TERMINAL)
    private var explicitlyChosen = visit != null || fromChat != null
    var agent by mutableStateOf(visit?.agent ?: fromChat ?: AgentSpec.CODEX_CLI)
        private set
    fun suggest(detected:Map<AgentSpec,String>?) {
        if (explicitlyChosen || detected.isNullOrEmpty() || agent in detected) return
        val available = AgentSpec.entries.firstOrNull { it in detected } ?: return
        agent = available
        resume = false
    }
    var directory by mutableStateOf(visit?.directory.orEmpty())
    var hosted by mutableStateOf(slot==2 || visit?.hosted == true)
    var resume by mutableStateOf(false)
    fun useWorkspace(project:HostedWorkspace) {
        require(project.slot==slot)
        choose(project.agent)
        tool=ComputerTool.AI
        hosted=true
        directory=project.directory
    }
    fun choose(value:AgentSpec) {
        explicitlyChosen = true
        agent = value
        resume = false
    }
}

/** Labels reveal neither work directories nor the contents of a pending approval. */
@Composable
internal fun ComputerSlotBar(current:ComputerSession,other:ComputerSession,inbox:List<PcRequest>,select:(Int)->Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical=4.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        listOf(current,other).sortedBy { it.slot }.forEach { session ->
            val active=session===current
            val waiting=inbox.count { it.slot==session.slot }
            val state=when {
                session.permission!=null || session.proposal!=null || session.review!=null -> "待确认"
                session.starting -> "连接中"
                session.awaiting -> "运行中"
                session.report!=null -> "有答复"
                session.connected -> "已连接"
                waiting>0 -> "$waiting 项待确认"
                else -> if(session.slot==2)"托管 AI" else "电脑"
            }
            Surface(
                onClick={if(!active)select(session.slot)},
                shape=RoundedCornerShape(14.dp),
                color=if(active)MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                modifier=Modifier.weight(1f).testTag("pc-slot-"+session.slot).semantics { selected=active }
            ) {
                Box(Modifier.heightIn(min=48.dp).padding(horizontal=6.dp),contentAlignment=Alignment.Center) {
                    Text("槽 "+session.slot+" · "+state,style=MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
internal fun ComputerBanner(desktop:Boolean) {
    val gradient=Brush.linearGradient(listOf(Color(0xFF302052),Color(0xFF50308F),Color(0xFF5B42A0)))
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(gradient).padding(18.dp),
        verticalAlignment=Alignment.CenterVertically) {
        Surface(color=Color.White.copy(alpha=.12f),shape=RoundedCornerShape(16.dp)) {
            Icon(if(desktop) Icons.Outlined.DesktopWindows else Icons.Outlined.Devices,null,
                Modifier.padding(12.dp).size(27.dp),tint=Color(0xFFE0D4FF))
        }
        Column(Modifier.padding(start=14.dp).weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Text(if(desktop)"选择要查看的电脑" else "连接你的电脑",
                color=Color.White,style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
            Text(if(desktop)"先在电脑助手中开启桌面共享" else "用电脑上的 AI、运行命令或传文件",
                color=Color(0xFFE8DEFF),style=MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun ComputerToolPicker(form:ComputerForm,desktop:()->Unit,changed:()->Unit) {
    val colors=MaterialTheme.colorScheme
    Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
        ComputerTool.entries.chunked(2).forEach { group ->
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                group.forEach { tool ->
                    val active=form.tool==tool
                    val icon=when(tool) {
                        ComputerTool.AI -> Icons.Outlined.AutoAwesome
                        ComputerTool.TERMINAL -> Icons.Outlined.Terminal
                        ComputerTool.FILES -> Icons.Outlined.FolderOpen
                        ComputerTool.DESKTOP -> Icons.Outlined.DesktopWindows
                    }
                    Surface(
                        onClick={
                            if(tool==ComputerTool.DESKTOP) desktop()
                            else if(!active){form.tool=tool;changed()}
                        },
                        shape=RoundedCornerShape(16.dp),
                        color=if(active)colors.primary else colors.surfaceContainer,
                        contentColor=if(active)colors.onPrimary else colors.onSurface,
                        modifier=Modifier.weight(1f).testTag(tool.tag).semantics {selected=active}
                    ) {
                        Row(Modifier.heightIn(min=57.dp).padding(horizontal=12.dp,vertical=10.dp),
                            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)) {
                            Icon(icon,null,Modifier.size(21.dp),tint=if(active)colors.onPrimary else colors.primary)
                            Text(tool.title,Modifier.weight(1f),style=MaterialTheme.typography.labelLarge)
                            if(active)Box(Modifier.size(6.dp).background(colors.onPrimary,CircleShape))
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AgentToolChooser(form:ComputerForm,detected:Map<AgentSpec,String>?,canInspect:Boolean,
    inspect:()->Unit,readProject:(()->Unit)?) {
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(form,detected) { form.suggest(detected) }
    val spec=form.agent
    val colors=MaterialTheme.colorScheme
    Row(verticalAlignment=Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            OutlinedButton({expanded=true},Modifier.fillMaxWidth().testTag("pc-agent-choice"),
                shape=RoundedCornerShape(14.dp),contentPadding=PaddingValues(horizontal=12.dp,vertical=10.dp)) {
                Text(spec.label,Modifier.weight(1f))
                Icon(Icons.Outlined.ExpandMore,null)
            }
            DropdownMenu(expanded,{expanded=false}) {
                AgentSpec.entries.sortedByDescending { detected?.containsKey(it)==true }.forEach { item ->
                    DropdownMenuItem(text={Column {
                        Text(item.label)
                        Text(when {
                            detected!=null && item !in detected -> "未在本次检测中发现"
                            item.hostedOnly -> "电脑托管 · 单次提问"
                            else -> "支持 ACP 对话"
                        },style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant)
                    }}, trailingIcon={if(item==spec)Icon(Icons.Outlined.Check,null)},
                        onClick={form.choose(item);expanded=false})
                }
            }
        }
        TextButton(inspect,enabled=canInspect,modifier=Modifier.testTag("pc-inventory")){
            Icon(Icons.Outlined.Refresh,null,Modifier.size(18.dp))
            Text(if(detected==null)" 检测工具" else " 重新检测")
        }
    }
    if(detected!=null)Text(when {
        spec !in detected -> "未检测到 "+spec.label+"，请核对电脑账号和安装位置。"
        else -> listOf("已发现 "+spec.label,detected[spec].orEmpty(),"登录需在电脑确认").filter{it.isNotBlank()}.joinToString(" · ")
    },style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant)
    if(form.slot==2){
        Text("仅接入电脑的托管槽 2。请在电脑启动对应的工具和目录，连接失败时不会切换到槽 1。",
            style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant,modifier=Modifier.testTag("pc-secondary-hosted"))
    } else if(spec.hostedOnly){
        Text("先在电脑开启同一工具的托管。每次提问独立，可读文件、断线接回。",
            style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant)
    } else {
        Row(verticalAlignment=Alignment.CenterVertically) {
            Text("电脑托管 · 断线后继续",Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium)
            Switch(form.hosted,{form.hosted=it;form.resume=false})
        }
        Text(if(form.hosted)"选择与电脑托管相同的工具和目录。" else "在电脑运行 "+spec.command+"，断开后可能结束。",
            style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant)
    }
    if(readProject!=null) {
        FilledTonalButton(onClick=readProject,enabled=canInspect,
            modifier=Modifier.fillMaxWidth().testTag("pc-read-project"),shape=RoundedCornerShape(14.dp)) {
            Icon(Icons.Outlined.FolderOpen,null,Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(if(form.slot==2)"读取槽 2 托管项目" else "读取托管项目")
        }
        if(!canInspect)Text("输入下方登录密码或使用手机密钥后，可自动填入工具和目录。",
            color=colors.onSurfaceVariant,style=MaterialTheme.typography.bodySmall)
    }
    OutlinedTextField(form.directory,{if(it.length<=500) form.directory=it},
        Modifier.fillMaxWidth().testTag("pc-workspace"),singleLine=true,label={Text("电脑工作目录")},
        shape=RoundedCornerShape(14.dp),placeholder={Text("D:\\Projects")})
}

@Composable
internal fun ResumeHostedAction(visit:AgentVisit,canLogin:Boolean,onResume:()->Unit) {
    Surface(color=MaterialTheme.colorScheme.primaryContainer,shape=RoundedCornerShape(16.dp)) {
        Row(Modifier.fillMaxWidth().padding(start=14.dp,end=8.dp,top=6.dp,bottom=6.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(visit.agent.label,style=MaterialTheme.typography.titleSmall)
                Text(if(canLogin)"仅接回原托管，不重发" else "请先在下方填写登录密码",
                    style=MaterialTheme.typography.bodySmall)
            }
            FilledTonalButton(onClick=onResume,enabled=canLogin,modifier=Modifier.testTag("pc-rejoin"),
                contentPadding=PaddingValues(horizontal=12.dp,vertical=6.dp)) {
                Text("接回上次任务")
            }
        }
    }
}

@Composable
internal fun TerminalShortcutRow(press:(TerminalKey)->Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top=6.dp),
        horizontalArrangement=Arrangement.spacedBy(5.dp)) {
        TerminalKey.entries.forEach { key ->
            FilledTonalButton({press(key)},shape=RoundedCornerShape(10.dp),
                modifier=Modifier.heightIn(min=40.dp).testTag("terminal-key-"+key.name),
                contentPadding=PaddingValues(horizontal=11.dp,vertical=4.dp)) {
                Text(key.label,fontSize=13.sp)
            }
        }
    }
}

@Composable
internal fun ReportAction(report:HostedReport,saving:Boolean,receipt:String,save:()->Unit) {
    Surface(color=MaterialTheme.colorScheme.surfaceContainerLow,shape=RoundedCornerShape(16.dp),
        modifier=Modifier.fillMaxWidth().testTag("pc-report")) {
        Row(Modifier.padding(horizontal=12.dp,vertical=6.dp),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text("本次答复 · Markdown",style=MaterialTheme.typography.labelLarge)
                Text(receipt.ifEmpty { if(report.bytes<1024)"共 "+report.bytes+" 字节"
                    else "共 "+((report.bytes+1023)/1024)+" KiB" },
                    style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            FilledTonalButton(save,enabled=!saving,modifier=Modifier.testTag("pc-save-report"),
                contentPadding=PaddingValues(horizontal=12.dp,vertical=8.dp)) {
                Icon(Icons.Outlined.Download,null,Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if(saving)"正在保存" else "保存到手机")
            }
        }
    }
}
