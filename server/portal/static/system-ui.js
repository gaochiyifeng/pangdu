(() => {
  "use strict";
  const routes={},actions={},titles={},s=a=>a.state.mobileSystem;
  const page=(id,title,render)=>{titles[id]=title;routes[id]=render;};
  const act=(id,fn)=>{actions[id]=fn;};
  const item=(a,title,route,value="",icon="",sub="",tail="")=>a.row(title,"sys-open",JSON.stringify([route,value]),icon,sub,tail);
  const input=(a,k,title,value="",type="text",attrs="")=>`<label class="life-field"><span>${a.esc(title)}</span><input class="field" id="sys-${k}" type="${type}" value="${a.esc(value)}" ${attrs}></label>`;
  const area=(a,k,title,value="")=>`<label class="life-field"><span>${a.esc(title)}</span><textarea class="field" id="sys-${k}" rows="4" maxlength="131072">${a.esc(value)}</textarea></label>`;
  const text=(a,k)=>a.$("sys-"+k)?.value.trim()||"";
  
  const rowText=(a,name,value)=>`<div class="life-rec"><strong>${a.esc(name)}</strong><small>${a.esc(value)}</small></div>`;
  const help=(a,label="使用帮助")=>`<a class="choice" href="help.html">${a.ico("circle-help")}<span class="grow">${a.esc(label)}</span>${a.ico("chevron-right",15)}</a>`;
  const date=()=>new Date().toLocaleString("zh-CN",{hour12:false});
  const id=()=>`${Date.now().toString(36)}${Math.random().toString(36).slice(2,8)}`;
  const caps={model:["模型连接","所选模型可用于对话。"],access:["无障碍服务","允许读取已授权应用的界面，并按指令交互。"],helper:["后台助手","为支持的应用提供独立执行窗口。"],notif:["发送通知","显示后台任务、语音和更新提醒。"],overlay:["悬浮窗","显示桌面角色和后台任务小屏。"],battery:["电池优化","让系统减少对后台任务的限制。"],sms:["短信读取","从已授权的短信中整理取件码。"],listener:["通知读取","从已授权的通知中整理生活信息。"]};
  const projectsDefaults={prompt:""};
  const siteLink=(a,title,href,icon)=>`<a class="choice" href="${a.esc(href)}">${a.ico(icon)}<span class="grow">${a.esc(title)}</span>${a.ico("arrow-up-right",15)}</a>`;
  const android=a=>siteLink(a,"下载 Android 版","download.html","download");
  let docQ="",micState="未检查",releaseName="",releaseChecked="";
  function init(a){
    const d=a.state.mobileSystem||={};
    if(!d.liveStorage){
      d.files=(d.files||[]).filter(f=>!["work","old","image"].includes(f.id));
      d.library=(d.library||[]).filter(f=>f.id!=="first");
      d.projects||={};d.liveStorage=true;d.storageScan=false;
    }
    document.addEventListener("input",e=>{if(e.target.id==="sys-doc-search"){docQ=e.target.value;const out=a.$("sys-doc-results");if(out)out.innerHTML=docList(a);}});
    if(navigator.permissions?.query){navigator.permissions.query({name:"microphone"}).then(permission=>{const update=()=>{micState=({granted:"已允许",denied:"已阻止",prompt:"使用时询问"})[permission.state]||"未检查";a.state.mic=permission.state==="granted";if(a.stack.at(-1)?.route==="permissions")a.refresh();};update();permission.onchange=update;}).catch(()=>{});}
  }
  act("sys-open",(a,v)=>{const [k,x]=JSON.parse(v);a.go(k,x);});
  page("settings","设置",a=>[
    ["模型连接与账号","connections","layers"],["语音与朗读","voice-settings","mic"],["权限与手机控制","permissions","shield-check"],["文件与设备","sys-exec","folder"],["资料库","sys-library","book-open"],
    ["生活服务接口","life-apis","plug"],["生活数据授权","life-privacy","shield-check"],["胖嘟账号","sys-account","user"],["版本更新","updates","download"],["反馈与帮助","sys-help","circle-help"]
  ].map(([n,r,i])=>a.goRow(n,r,i)).join(""));
  page("permissions","权限与手机控制",a=>a.row("检查麦克风权限","sys-mic","","mic","仅在检查时打开麦克风",micState)+a.goRow("手机能力","sys-capabilities","list-checks")+a.goRow("应用控制权限","sys-apps","shield-check"));
  act("sys-mic",async(a,v,btn)=>{
    if(!navigator.mediaDevices?.getUserMedia){a.toast("当前页面无法访问麦克风，请使用支持录音的浏览器并通过 HTTPS 打开。");return;}
    btn.disabled=true;
    try{const stream=await navigator.mediaDevices.getUserMedia({audio:true});stream.getTracks().forEach(track=>track.stop());micState="已允许";a.state.mic=true;}
    catch(error){micState=error.name==="NotAllowedError"?"未获授权":error.name==="NotFoundError"?"没有录音设备":"无法访问";a.state.mic=false;}
    finally{btn.disabled=false;if(a.stack.at(-1)?.route==="permissions")a.refresh();a.toast(micState);}
  });
  page("sys-capabilities","手机能力",a=>Object.entries(caps).map(([k,[n]])=>item(a,n,"sys-cap",k,"shield-check","",k==="model"?(window.pdModels?.hasConnection(a)?"已连接":"待连接"):"在 Android 版设置")).join(""));
  page("sys-cap","能力设置",(a,k)=>caps[k]?a.heading(caps[k][0])+a.note(caps[k][1])+(k==="model"?a.goRow("管理模型连接","connections","layers"):a.note("请打开 Android 版，在手机系统设置中检查并授予所需权限。")+android(a)):a.note("未找到此能力。"));
  page("sys-apps","应用控制权限",a=>a.note("打开 Android 版的「权限与手机控制」，从手机已安装的应用中选择允许读取或操作的应用。")+android(a));
  page("sys-exec","文件与设备",a=>a.goRow("本地文本文件","sys-terminal","file-text")+a.goRow("本地文件占用","sys-storage","list-filter")+a.goRow("Android 执行环境","sys-env","layers")+a.goRow("桌面小组件","sys-widgets","message-square"));
  page("sys-env","Android 执行环境",a=>a.note("在 Android 版的「后台执行」中可检查应用沙盒、无线调试和 Shizuku 等执行条件。")+android(a));
  page("sys-terminal","本地文本文件",a=>(s(a).files.length?s(a).files.map(f=>item(a,f.name,"sys-file",f.id,"file-text",f.cat)).join(""):a.note("尚未保存文件。"))+a.goRow("新建或导入文本","sys-file-new","plus")+a.note("这些文件保存在当前浏览器。"));
  page("sys-file-new","新建或导入文件",a=>input(a,"filename","文件名称","","text",'maxlength="64"')+area(a,"content","内容")+a.solid("保存文件","sys-file-save","")+`<label class="life-field"><span>或选择本地文件</span><input id="sys-file-upload" type="file" accept=".txt,.md,.markdown"></label>`+a.row("导入所选文件","sys-file-import","","plus"));
  page("sys-file","文件内容",(a,k)=>{const f=s(a).files.find(d=>d.id===k);if(!f)return a.note("文件已移除。");return a.heading(f.name)+area(a,"content","内容",f.body)+a.solid("保存修改","sys-file-save",k)+a.row("删除此文件","sys-file-drop",k,"trash-2");});
  act("sys-file-save",(a,k)=>{const d=s(a),name=text(a,"filename"),body=a.$("sys-content").value;if(k){const f=d.files.find(f=>f.id===k);if(f)f.body=body;}else{if(!name||d.files.some(f=>f.name===name)){a.toast("请填写未使用的文件名");return;}d.files.push({id:id(),name,body,cat:"文档"});}a.persist();a.back();});
  async function readTextFile(a,inputId){
    const file=a.$(inputId)?.files?.[0];
    if(!file||!/\.(txt|md|markdown)$/i.test(file.name))throw Error("请选择 TXT 或 Markdown 文件。");
    if(file.size>128*1024)throw Error("请选择 128 KB 以内的文本文件。");
    return {name:file.name,body:await file.text(),id:id()};
  }
  act("sys-file-import",async(a,v,btn)=>{btn.disabled=true;try{const f=await readTextFile(a,"sys-file-upload");if(!btn.isConnected)return;if(s(a).files.some(x=>x.name===f.name))throw Error("同名文件已存在。");s(a).files.push({...f,cat:"导入文件"});a.persist();a.back();}catch(e){a.toast(e.message);}finally{btn.disabled=false;}});
  act("sys-file-drop",(a,k)=>{s(a).files=s(a).files.filter(f=>f.id!==k);a.persist();a.back();});
  page("sys-storage","本地文件占用",a=>{const files=s(a).files,bytes=files.reduce((total,f)=>total+new Blob([f.body||""]).size,0);return rowText(a,"已保存文本",`${files.length} 个文件 · ${bytes.toLocaleString()} 字节`)+a.goRow("管理文件","sys-terminal","file-text");});
  function docList(a){const q=docQ.trim().toLowerCase(),ls=s(a).library.filter(f=>`${f.name} ${f.body}`.toLowerCase().includes(q));return ls.map(f=>item(a,f.name,"sys-doc",f.id,"file-text",f.type)).join("")||a.note(q?"没有匹配的资料。":"暂无资料。");}
  page("sys-library","资料库",a=>input(a,"doc-search","搜索资料",docQ,"search",'placeholder="按名称或正文搜索"')+`<div id="sys-doc-results">${docList(a)}</div>`+a.goRow("导入资料","sys-doc-new","plus"));
  page("sys-doc-new","导入资料",a=>`<label class="life-field"><span>TXT 或 Markdown，最多 128 KB</span><input type="file" id="sys-doc-upload" accept=".txt,.md,.markdown"></label>`+a.solid("导入所选文件","sys-doc-import","","plus"));
  act("sys-doc-import",async(a,v,btn)=>{btn.disabled=true;try{const f=await readTextFile(a,"sys-doc-upload");if(!btn.isConnected)return;if(s(a).library.some(x=>x.name===f.name))throw Error("同名资料已经存在。");s(a).library.unshift({...f,type:/\.txt$/i.test(f.name)?"文本":"Markdown"});a.persist();a.back();}catch(e){a.toast(e.message);}finally{btn.disabled=false;}});
  page("sys-doc","资料详情",(a,k)=>{const f=s(a).library.find(d=>d.id===k);return f?a.heading(f.name)+a.note(f.body||"此条目没有可读取的正文。")+(f.body?a.row("在对话中引用","sys-doc-chat",k,"message-square"):"")+a.row("移出资料库","sys-doc-drop",k,"trash-2"):a.note("资料已移除。");});
  act("sys-doc-chat",(a,k)=>{const f=s(a).library.find(d=>d.id===k);if(!f?.body)return;const draft=a.getDraft();a.updateDraft({text:draft.text||`请参考《${f.name}》`,attachment:f.name,file:{id:f.id,name:f.name,size:new Blob([f.body]).size,text:f.body,kind:f.type==="Markdown"?"md":"txt"}});a.close(false);a.composer();});
  act("sys-doc-drop",(a,k)=>{s(a).library=s(a).library.filter(f=>f.id!==k);a.persist();a.back();});
  page("project-rules","项目指令",(a,name)=>{const p=Object.hasOwn(s(a).projects,name)?s(a).projects[name]:projectsDefaults;return a.heading(name)+area(a,"project-prompt","给此项目的指令",p.prompt)+a.solid("保存项目指令","sys-project-save",name);});
  act("sys-project-save",(a,n)=>{if(Object.hasOwn(Object.prototype,n))return;s(a).projects[n]={...projectsDefaults,prompt:text(a,"project-prompt")};a.persist();a.back();});
  page("sys-widgets","桌面小组件",a=>a.note("安装 Android 版后，长按手机桌面的空白处，打开小组件列表并选择胖嘟。")+android(a));
  page("sys-account","胖嘟账号",a=>siteLink(a,"打开账号中心","account.html","user")+a.note("当前网页中的聊天和资料保存在此浏览器。"));
  page("updates","Android 版本更新",a=>a.solid("检查更新","sys-update","","refresh-cw")+(releaseName?rowText(a,"已发布版本",releaseName)+rowText(a,"查询时间",releaseChecked):"")+siteLink(a,"下载与安装说明","download.html","download"));
  act("sys-update",async(a,v,btn)=>{btn.disabled=true;try{
    const data=await window.pangduRelease.load(); releaseName=data.version; releaseChecked=date(); if(btn.isConnected)a.refresh();
  }catch(error){releaseName="";releaseChecked="";if(btn.isConnected)a.refresh();a.toast(error.message);}finally{btn.disabled=false;}});
  page("sys-help","反馈与帮助",a=>siteLink(a,"提交反馈","index.html#feedback","message-square")+siteLink(a,"查询反馈进度","index.html#history","inbox")+help(a)+a.goRow("初次使用","sys-onboard","play")+a.goRow("关于胖嘟","sys-about","circle-help"));
  page("sys-about","关于胖嘟",a=>`<div class="settings-summary"><img src="assets/pangdu-app.svg" alt="" width="44" height="44"><div><b>胖嘟</b><small>网页版</small></div></div>`+a.goRow("Android 版本更新","updates","download")+help(a)+siteLink(a,"产品官网","index.html","arrow-up-right"));
  page("sys-onboard","初次使用",a=>a.goRow("1. 连接模型","connections","layers")+a.goRow("2. 选择胖嘟形象","companion","paw-print")+a.goRow("3. 导入资料","sys-library","file-text")+a.solid("完成","back","","check"));
  (window.pdModules ||= []).push({init,routes,actions,titles});
})();
