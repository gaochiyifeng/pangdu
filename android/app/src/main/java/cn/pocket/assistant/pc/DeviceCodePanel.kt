package cn.pocket.assistant.pc

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*

// Only diagnose a failed lookup. Selecting a saved bookmark needs no local network.
private fun discoveryHint(context: Context): String {
    val onLan = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val current = manager?.activeNetwork?.let { manager.getNetworkCapabilities(it) }
        current?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
            current?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
    }.getOrNull()
    return if (onLan == false) "手机尚未连上 Wi-Fi 或有线网络。请和电脑接入同一网络，或改用扫码。"
    else "没有找到唯一的电脑。请检查电脑上的同网发现，或改用扫码。"
}

@Composable
internal fun DeviceCodePanel(vm:ComputerSession){
    val owner=LocalLifecycleOwner.current
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var text by remember{mutableStateOf("")}
    val code=DeviceCode.digits(text)
    val saved=remember(code,vm.computers){DeviceCode.saved(text,vm.computers)}
    var candidate by remember{mutableStateOf<DeviceCode.Candidate?>(null)}
    var work by remember{mutableStateOf<Job?>(null)}
    var notice by remember{mutableStateOf("")}
    var client by remember{mutableStateOf<PcTerminal?>(null)}
    var reviewed by remember{mutableStateOf<Computer?>(null)}
    var user by remember{mutableStateOf("")}
    var name by remember{mutableStateOf("")}
    fun reset(){
        work?.cancel()
        work=null
        client?.let{old->Thread({old.close()},"PangduCodeClose").start()}
        client=null
        candidate=null
        reviewed=null
        user=""
        notice=""
    }
    DisposableEffect(owner){
        val observer=LifecycleEventObserver {_,event->if(event==Lifecycle.Event.ON_STOP)reset()}
        owner.lifecycle.addObserver(observer)
        onDispose{owner.lifecycle.removeObserver(observer);reset()}
    }
    fun find(value:String) {
        if(work!=null || DeviceCode.saved(value,vm.computers).isNotEmpty())return
        notice="正在同一 Wi-Fi / 热点查找…"
        val task=scope.launch(start=CoroutineStart.LAZY){
            try {
                // First probe zero-config UDP beacon (works on Wi-Fi AND Mobile Hotspot!).
                val beacon = runCatching { LanBeaconDiscovery.findByDeviceCode(value) }.getOrNull()
                ensureActive()
                if (beacon != null) {
                    val pc = beacon.toComputer()
                    vm.remember(pc)
                    vm.select(pc)
                    notice = ""
                    return@launch
                }
                val result=runCatching{discoverByCode(context,value)}.getOrNull()
                ensureActive()
                if(result==null){
                    notice=discoveryHint(context)
                } else {
                    name=""
                    candidate=result
                    notice=""
                }
            } finally { if(work===currentCoroutineContext().job)work=null }
        }
        work=task
        task.start()
    }
    fun verify(target:DeviceCode.Candidate){
        if(work!=null)return
        val proposed=runCatching{target.unverified(name,user)}.getOrElse{
            notice="请检查电脑名称和 Windows 用户名"
            return
        }
        notice="正在核对电脑身份…"
        val session=PcTerminal()
        client=session
        val task=scope.launch(start=CoroutineStart.LAZY){
            try {
                // An empty pin forces the normal SSH identity-review path before any authentication.
                val pin=withContext(Dispatchers.IO){
                    try {
                        session.connect(proposed,null,null)
                        null
                    }catch(first:IdentityReview){first.actual.takeUnless { first.changed }}
                    finally{session.close()}
                }
                ensureActive()
                val pc=pin?.let{target.verified(proposed,it,vm.computers)}
                if(pc==null)notice="电脑身份不一致，已拒绝。请在电脑上重新扫码。"
                else { reviewed=pc;notice="" }
            }catch(cancel:CancellationException){throw cancel}
            catch(e:Exception){notice=pcError(e)}
            finally {
                if(client===session)client=null
                if(work===currentCoroutineContext().job)work=null
            }
        }
        work=task
        task.start()
    }
    OutlinedTextField(
        value=text,
        onValueChange={next->
            if(next.length<=11 && next.all{it in '0'..'9' || it==' '}){
                text=next
                notice=""
            }
        },
        modifier=Modifier.fillMaxWidth().testTag("desktop-code"),
        enabled=work==null,
        label={Text("电脑设备码")},
        placeholder={Text("123 456 789",fontFamily=FontFamily.Monospace)},
        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),
        textStyle=MaterialTheme.typography.titleLarge.copy(fontFamily=FontFamily.Monospace),
        singleLine=true
    )
    if(candidate==null) {
        when {
            work!=null -> TextButton({reset()}){Text("取消查找")}
            code==null -> Text(when {
                text.isBlank() -> "输入电脑上显示的 9 位数字，或直接扫码。"
                text.count { it.isDigit() } == 6 -> "设备码有 9 位。六位码只用于核对本次共享。"
                text.count { it.isDigit() } < 9 -> "请补全电脑助手首页的 9 位设备码。"
                else -> "请核对 9 位设备码，按 123 456 789 的格式输入。"
            },style=MaterialTheme.typography.bodySmall,modifier=Modifier.testTag("pc-code-hint"))
            saved.size>1 && saved.map{it.fingerprint}.distinct().size==1 &&
                saved.distinctBy { it.user to it.port }.size==saved.size -> {
                Text("请选择这台电脑的登录账号")
                saved.forEach { entry ->
                    OutlinedButton({
                        if(DeviceCode.saved(code,vm.computers)==saved)vm.select(entry)
                    },Modifier.fillMaxWidth()){
                        Text(entry.user.ifBlank{"待填写账号"}+" · "+entry.host+" · "+entry.port)
                    }
                }
            }
            saved.size>1 -> Text("设备码有冲突，请扫码或核对已保存的电脑。",color=MaterialTheme.colorScheme.error)
            saved.size==1 -> {
                val match=saved.single()
                Button({
                    if(DeviceCode.saved(code,vm.computers).singleOrNull()==match)vm.select(match)
                },Modifier.fillMaxWidth().testTag("desktop-code-saved")){
                    Text(match.name+" · "+DeviceCode.format(code)+"  ›",maxLines=1)
                }
            }
            else -> {
                Text("支持同一 Wi-Fi 或手机热点自动查找免配置电脑（跨网请点上方实时扫码）。",
                    style=MaterialTheme.typography.bodySmall,modifier=Modifier.testTag("pc-code-prepare"))
                Button({find(code)},Modifier.fillMaxWidth().testTag("desktop-code-search")){
                    Text("同网 / 热点查找 "+DeviceCode.format(code))
                }
            }
        }
        if(notice.isNotEmpty())Text(notice,style=MaterialTheme.typography.bodyMedium)
    }
    candidate?.let{target->
        val confirmed=reviewed
        AlertDialog(onDismissRequest={reset()}, title={Text("核对电脑 · "+DeviceCode.format(target.code))},
            text={ Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
                Text(target.host+" · SSH "+target.port,style=MaterialTheme.typography.bodyMedium)
                if(confirmed==null){
                    Text("填入电脑助手首页显示的 Windows 用户名，或返回扫码自动填写。")
                    Text("核对身份只读取电脑指纹。保存书签后再登录。",style=MaterialTheme.typography.bodySmall)
                    OutlinedTextField(user,{if(it.length<=100)user=it},singleLine=true,enabled=work==null,label={Text("Windows 用户名")})
                    OutlinedTextField(name,{if(it.length<=60)name=it},singleLine=true,enabled=work==null,label={Text("备注（选填）")},
                        placeholder={Text(Computer.displayName("",user).ifEmpty{"默认使用用户名"})})
                }else {
                    Text(listOf(confirmed.name,confirmed.user).distinct().joinToString(" · "))
                    Text("请与电脑上显示的 SSH 指纹逐字核对，完全一致后再保存。")
                    SelectionContainer{Text(confirmed.fingerprint,fontFamily=FontFamily.Monospace)}
                }
                if(notice.isNotEmpty())Text(notice)
            }},
            confirmButton={TextButton(onClick={
                if(confirmed==null)verify(target)
                else {
                    val fresh=target.verified(confirmed.copy(fingerprint=""),confirmed.fingerprint,vm.computers)
                    if(fresh==null)notice="信息已变化，请重新查找"
                    else runCatching{vm.remember(fresh)}.onFailure{notice="无法保存，请检查设备数量"}
                }
            },enabled=work==null && user.isNotBlank()){
                Text(if(confirmed==null)"核对身份" else "指纹一致，保存")
            }},
            dismissButton={TextButton({reset()}){Text("取消")}})
    }
}
