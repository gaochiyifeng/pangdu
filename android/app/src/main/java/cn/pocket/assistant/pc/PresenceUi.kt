package cn.pocket.assistant.pc

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import java.text.DateFormat
import java.util.Date

@Composable
internal fun PresenceButton(pc:Computer,vm:ComputerSession) {
    if(pc.pairedPhone.isEmpty())return
    var open by remember(pc){mutableStateOf(false)}
    val scope=rememberCoroutineScope()
    val owner=LocalLifecycleOwner.current
    var saved by remember(pc){mutableStateOf(vm.directory(pc))}
    var auto by remember(pc){mutableStateOf(vm.refreshEnabled(pc))}
    var inList by remember(pc){mutableStateOf(vm.listRefreshEnabled(pc))}
    var pulse by remember(pc,saved){mutableStateOf<Presence.Record?>(null)}
    var status by remember(pc,saved){mutableStateOf("")}
    var url by remember(pc){mutableStateOf(saved)}
    var entry by remember(pc){mutableStateOf<Presence.Record?>(null)}
    var notice by remember(pc){mutableStateOf("")}
    var job by remember(pc){mutableStateOf<Job?>(null)}
    fun close(){
        job?.cancel()
        job=null
        entry=null
        notice=""
        url=saved
        open=false
    }
    LaunchedEffect(owner,pc,saved,auto,open){
        if(!auto || saved.isEmpty() || open)return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED){
            try{
                status="正在查心跳…"
                monitorPresence(
                    allowed={vm.selected==pc && !vm.connected && !vm.starting &&
                        vm.refreshEnabled(pc) && saved==vm.directory(pc) && !open},
                    query={withContext(Dispatchers.IO){Presence.query(pc,saved,PairingKey.get(pc.id,false))}},
                    publish={record,message->pulse=record;status=message}
                )
            } finally {
                pulse=null
                status=""
            }
        }
    }
    Row(Modifier.fillMaxWidth(),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
        TextButton({
            url=saved
            entry=pulse?.takeIf{it.valid(System.currentTimeMillis())}
            open=true
        },Modifier.testTag("pc-presence")){Text("跨网找回")}
        if(auto && status.isNotEmpty())Text(status,style=MaterialTheme.typography.bodySmall,
            modifier=Modifier.weight(1f).testTag("pc-presence-state"))
    }
    if(!open)return
    DisposableEffect(owner,pc) {
        val observer=object:DefaultLifecycleObserver {
            override fun onStop(owner:LifecycleOwner){close()}
        }
        owner.lifecycle.addObserver(observer)
        onDispose{owner.lifecycle.removeObserver(observer);job?.cancel()}
    }
    LaunchedEffect(entry) {
        val current=entry?:return@LaunchedEffect
        delay((current.seen+90_000L-System.currentTimeMillis()).coerceIn(1L,90_000L))
        if(entry===current){entry=null; notice="心跳已过期，请重新查询"}
    }
    fun query(){
        val base=runCatching{Presence.origin(url)}.getOrNull()
        if(base==null){notice="请填写 HTTPS 服务地址，不含路径、账号和参数";return}
        notice="正在查询…"
        entry=null
        job=scope.launch {
            try {
                val result=withContext(Dispatchers.IO) {
                    Presence.query(pc,base,PairingKey.get(pc.id,false))
                }
                ensureActive()
                if(vm.selected!=pc || vm.connected || vm.starting)return@launch
                if(result==null){notice="未找到有效心跳。请检查电脑助手、手机配对和两端时间。";return@launch}
                if(saved!=base){auto=false;inList=false}
                vm.directory(pc,base)
                saved=base
                url=base
                entry=result
                notice=if(result.routes.isEmpty())"收到心跳，但电脑没有上报可用公网地址。仍可使用已保存的直连线路。" else ""
            } catch(cancel:CancellationException){throw cancel}
            catch(_:PairingRejected){notice="手机配对记录不可用，请重新配对"}
            catch(_:Exception){notice="查询失败，请核对服务地址、证书和电脑端口"}
            finally {job=null}
        }
    }
    AlertDialog(onDismissRequest=::close,title={Text("跨网找回 · "+pc.name)},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
            Text("电脑端打开「配对手机 → 自建地址簿」。输入同一服务地址，查询会提交配对公钥和签名，成功后记住地址。")
            OutlinedTextField(url,{if(it.length<=300){url=it;notice="";entry=null}},Modifier.fillMaxWidth(),
                enabled=job==null,singleLine=true,label={Text("HTTPS 服务地址")})
            if(saved.isNotBlank() && saved==url)Row(Modifier.fillMaxWidth(),
                verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
                Text("查看这台电脑时每 30 秒查一次心跳",Modifier.weight(1f),style=MaterialTheme.typography.bodySmall)
                Switch(auto,{on->
                    vm.setRefreshEnabled(pc,on)
                    auto=on
                    if(!on){pulse=null;status=""}
                },enabled=job==null,modifier=Modifier.testTag("pc-presence-refresh"))
            }
            if(saved.isNotBlank() && saved==url)Row(Modifier.fillMaxWidth(),
                verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
                Text("在电脑列表中看到这台电脑时也每 30 秒查询",Modifier.weight(1f),
                    style=MaterialTheme.typography.bodySmall)
                Switch(inList,{on->
                    vm.setListRefreshEnabled(pc,on)
                    inList=on
                },enabled=job==null,modifier=Modifier.testTag("pc-presence-list-refresh"))
            }
            entry?.let{result->
                Text("最近心跳 "+DateFormat.getTimeInstance().format(Date(result.seen))+" · 暂未连接")
                if(result.routes.isNotEmpty()){
                    Text("原地址 "+pc.host)
                    Text("优先地址 "+result.routes.first())
                    result.propose(pc,System.currentTimeMillis())?.altHost?.takeIf{it.isNotBlank()}?.let{Text("备用地址 "+it)}
                    Text("更新后需手动连接，仍会核对原电脑指纹并请求授权。",style=MaterialTheme.typography.bodySmall)
                }
            }
            if(notice.isNotBlank())Text(notice)
            if(saved.isNotBlank())TextButton({
                vm.directory(pc,"")
                auto=false;inList=false;pulse=null;status=""
                saved="";url="";entry=null;notice="已清除本机服务地址"
            },enabled=job==null){Text("清除服务地址")}
        }
    },confirmButton={
        TextButton({
            val next=entry?.propose(pc,System.currentTimeMillis())
            if(next==null)query()
            else if(vm.selected==pc && !vm.starting && !vm.connected){
                vm.remember(next)
                vm.status="地址已更新，请确认后连接"
                close()
            }
        },enabled=job==null){
            Text(if(entry?.routes.isNullOrEmpty())"查询心跳" else "更新地址")
        }
    },dismissButton={TextButton(::close){Text("取消")}})
}
