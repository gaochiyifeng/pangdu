(() => {
  "use strict";
  const md=window.markdownit({html:false,linkify:false,breaks:true,typographer:false}).disable("image");
  md.validateLink=url=>/^https?:\/\//i.test(url);
  md.renderer.rules.link_open=(tokens,i,opts,env,self)=>{tokens[i].attrSet("target","_blank");tokens[i].attrSet("rel","noopener noreferrer");return self.renderToken(tokens,i,opts);};
  md.renderer.rules.table_open=()=>'<div class="md-table" tabindex="0" role="region" aria-label="表格"><table>';
  md.renderer.rules.table_close=()=>'</table></div>';
  const jobs=new Map();
  const titles={"chat-options":"对话选项","chat-find":"在对话中查找","chat-rename":"重命名","chat-delete":"删除对话","project-rules":"项目指令","file-preview":"附件预览","chat-share":"分享与剪贴板",attachment:"添加附件","message-menu":"消息操作",confirm:"确认家电指令"};
  const inp=(a,id,label,value="")=>`<label class="section-name" for="${id}">${a.esc(label)}</label><input class="field" id="${id}" value="${a.esc(value)}">`;
  const download=(a,c)=>a.download(`${c.title.replace(/[\\/:*?"<>|]/g,"_")}.md`,`# ${c.title}\n\n`+c.messages.map(m=>`## ${m.role==="user"?"我":a.state.assistant}\n\n${m.attachment?`附件：${m.attachment}\n\n`:""}${m.text}`).join("\n\n"));
  const ended=t=>["已停止","已完成"].includes(t.status);
  function ensureTask(a,c,m){
    if(!m.task)return;
    if(!m.task.id)m.task.id="reply-"+a.newId();
    if(m.task.status==="已结束")m.task.status="已完成";
  }
  function* taskRefs(a){for(const c of a.state.chats)for(const m of c.messages)if(m.task&&!m.lifeTaskId)yield {c,m,t:m.task};}
  const byTask=(a,id)=>{for(const ref of taskRefs(a))if(ref.t.id===id)return ref;};
  const taskFor=(a,m)=>m.lifeTaskId?a.state.life?.taskList?.[m.lifeTaskId]:m.task;
  const jumpButton=(a,m)=>m.jump?`<button class="text-button" ${m.jumpScene?a.action("life-open",`life-scene|${m.jumpScene}`):a.action("go",m.jump)}>查看详情 ${a.ico("arrow-up-right",12)}</button>`:"";
  function card(a,task,index){
    const paused=task.status==="已暂停",run=task.status==="进行中",s=task.steps;
    return `<details class="trace-card" data-trace="${index}"><summary><span class="trace-symbol">${a.ico(run?"loader-circle":paused?"pause":task.status==="已停止"?"square":"list-checks",15)}</span><b>${a.esc(task.title||task.name)}</b><small>${a.esc(task.status)} · ${task.done}/${s.length}</small>${a.ico("chevron-down",13)}</summary><ol>${s.map((x,j)=>`<li class="${j<task.done?"done":""}">${a.ico(j<task.done?"circle-check":"circle",14)}${a.esc(x)}</li>`).join("")}</ol><button type="button" class="text-button" ${a.action("life-open",`task-detail|${task.id}`)}>任务详情 ${a.ico("arrow-up-right",12)}</button></details>${paused||run?`<button class="text-button" ${a.action("rich-task-control",`${task.id}|${paused?"resume":"pause"}`)}>${paused?"继续任务":"暂停任务"}</button>`:""}`;
  }
  function modelStamp(a,model){
    if(!model?.name)return "";
    const label=model.effort?`${model.name} · ${model.effort}推理`:model.name;
    const title=model.vendor?`${model.vendor} · ${label}`:label;
    return `<span class="stamp reply-model" title="${a.esc(title)}">${a.esc(label)}</span>`;
  }
  function turn(a,m,i){
    const file=m.attachment?`<button type="button" class="attachment-chip" ${a.action("rich-file",i)}>${a.ico("paperclip",14)}${a.esc(m.attachment)}${a.ico("chevron-right",12)}</button>`:"";
    if(m.role==="user")return `<div id="msg-${i}" class="chat-turn user-turn">${file}${m.text?`<div class="user-bubble md-copy">${md.render(String(m.text))}</div>`:""}</div>`;
    const t=taskFor(a,m);
    return `<article id="msg-${i}" class="chat-turn"><div class="bot-byline"><span class="brand-mark"></span><b>${a.esc(a.state.assistant)}</b>${modelStamp(a,m.replyModel)}<span class="stamp">${a.esc(m.time)}</span><button class="msg-menu" title="消息操作" aria-label="消息操作" ${a.action("rich-menu",i)}>${a.ico("ellipsis",16)}</button></div>${t?card(a,t,i):""}<div class="md-copy" aria-live="polite">${m.pending?a.note("正在等待模型回复…"):md.render(String(m.text||""))}</div>${(!t||t.status==="已完成")?jumpButton(a,m):""}</article>`;
  }
  function speak(a,text){if(window.pdPersonaSpeak)return window.pdPersonaSpeak(a,text);if(!("speechSynthesis" in window)){a.toast("此浏览器不支持朗读");return;}speechSynthesis.cancel();const u=new SpeechSynthesisUtterance(text);u.lang="zh-CN";speechSynthesis.speak(u);}
  function control(a,id,op){return window.pdLifeTask?.control(a,id,op);}
  function stop(a){jobs.get(a.current().id)?.abort();}
  function respond(a,msg,source=msg){
    const c=a.current();
    if(jobs.has(c.id))return false;
    const controller=new AbortController();
    const i=c.messages.indexOf(source),history=c.messages.slice(0,i+1);
    const reply={role:"bot",pending:true,text:"",time:a.now(),requestId:msg.requestId,sourceIndex:i,
      replyModel:window.pdModels.describeModel(a,msg.requestModel)};
    c.messages.push(reply);jobs.set(c.id,controller);
    const timer=setTimeout(()=>controller.abort("timeout"),90000);
    window.pdModels.reply(a,c,msg,history,controller.signal).then(content=>{
      if(controller.signal.aborted)throw Error();
      reply.text=content;
      if(c===a.current()&&a.state.chatRead)speak(a,content);
    }).catch(error=>{
      reply.failed=true;
      reply.text=controller.signal.aborted?(controller.signal.reason==="timeout"?"等待模型超时，请重试。":"已停止等待模型回复。"):error.message;
    }).finally(()=>{
      clearTimeout(timer);jobs.delete(c.id);delete reply.pending;
      a.persist();
      if(c===a.current()){
        const feed=a.$("chat-feed");
        a.chat(feed.scrollHeight-feed.clientHeight-feed.scrollTop<120?"bottom":"keep");
      }
    });
    return true;
  }
  function retrySource(c,i){const m=c.messages[i];if(!m||m.lifeTaskId||m.temp)return;if(Number.isInteger(m.sourceIndex)&&c.messages[m.sourceIndex]?.role==="user")return c.messages[m.sourceIndex];return c.messages.slice(0,i).reverse().find(x=>x.role==="user"&&(!(m.sourceRequest||m.requestId)||x.requestId===(m.sourceRequest||m.requestId)));}
  function find(a,c,q=""){
    if(!q.trim())return a.note("输入关键词后可直接跳到对应消息。");
    const lower=q.trim().toLowerCase(), hits=c.messages.flatMap((m,i)=>{const s=m.text||m.attachment||"",pos=s.toLowerCase().indexOf(lower);return pos<0?[]:[a.row(s.slice(Math.max(0,pos-12),pos+50),"rich-locate",`${c.id}|${i}`,"search",m.role==="user"?"我":a.state.assistant)];});return hits.join("")||a.note("没有找到匹配的消息。");
  }
  const routes={
    "chat-options"(a,v){const c=a.state.chats.find(x=>x.id===v)||a.current();return a.heading(c.title)+a.row("查找消息","rich-find",c.id,"search")+a.row("导出 Markdown","rich-export",c.id,"download")+a.row("重命名","rich-rename",c.id,"pencil")+a.row("移动到项目","move-options",c.id,"folder")+a.row(c.archived?"恢复对话":"归档对话","archive",c.id,"archive")+a.row("删除对话","rich-delete",c.id,"trash-2")+a.goRow("分享与剪贴板","chat-share","share-2");},
    "chat-find"(a,v){return inp(a,"rich-query","搜索对话内容")+`<div data-cid="${a.esc(v)}" id="rich-found">${find(a,a.current())}</div>`;},
    "chat-rename"(a,v){const c=a.state.chats.find(x=>x.id===v);return inp(a,"rich-name","对话名称",c.title)+a.solid("保存","rich-rename-save",v);},
    "chat-delete"(a,v){return a.note(`将从此浏览器删除「${a.state.chats.find(x=>x.id===v)?.title}」。`)+a.solid("删除此对话","rich-delete-yes",v)+a.row("保留对话","back","","arrow-left");},
    "project-rules"(a,v){return a.heading(v)+`<label for="project-instructions">项目指令</label><textarea class="field" id="project-instructions" rows="5">${a.esc(a.state.rules?.[v]||"")}</textarea>`+a.solid("保存指令","rich-rules-save",v);},
    "message-menu"(a,v){const c=a.current(),m=c.messages[Number(v)],from=retrySource(c,Number(v));if(m?.pending)return a.note("正在等待模型回复。");return (m?.text&&!m.failed?a.row("朗读这条回复","rich-speak",v,"volume-2"):"")+a.row("从这里创建分支","rich-branch",v,"git-branch")+(from&&!c.messages[Number(v)]?.pending?a.row("重新生成","rich-regen",v,"refresh-cw"):"");},
    attachment(a){return `<label class="choice" for="local-attach">${a.ico("file-up")}<span class="grow">选择本机文件<small>Markdown、纯文本</small></span>${a.ico("chevron-right",15)}</label><input class="a11y" id="local-attach" type="file" accept=".md,.markdown,.txt,text/plain,text/markdown">`+a.goRow("粘贴文本或链接","chat-share","clipboard");},
    "file-preview"(a,v){const f=(v==="draft"?a.getDraft():a.current().messages[Number(v)])?.file;if(!f)return a.note("此历史附件仅保存了名称。");return a.heading(f.name)+a.note(`${Math.ceil(f.size/1024)} KB · 本机附件`)+(f.kind==="md"?`<div class="md-copy">${md.render(f.text||"")}</div>`:f.kind==="txt"?`<pre class="file-plain">${a.esc(f.text||"")}</pre>`:a.note("此文件仅保留名称。"));},
    "chat-share"(a){return `<label for="share-text">分享的文字或链接</label><textarea id="share-text" class="field" rows="4"></textarea>`+a.row("从剪贴板读取","rich-clipboard","","clipboard")+["提问","总结","翻译","记入记忆"].map(x=>a.row(x,"rich-share",x,"arrow-up-right")).join("");},
    confirm(a){return a.note("请在 Android 版连接实际设备后发送家电指令。");}
  };
  const actions={};
  for(const [action,route] of Object.entries({"rich-find":"chat-find","rich-menu":"message-menu","rich-file":"file-preview","rich-rename":"chat-rename","rich-delete":"chat-delete"}))actions[action]=(a,v)=>a.go(route,v);
  Object.assign(actions,{
    "rich-locate"(a,v){const [id,i]=v.split("|");a.openChat(id);const el=a.$(`msg-${i}`);el?.scrollIntoView({block:"center"});el?.classList.add("found-msg");},
    "rich-rename-save"(a,v){const n=a.$("rich-name").value.trim();if(!n)return;const c=a.state.chats.find(x=>x.id===v);c.title=n.slice(0,70);a.persist();a.chat();a.back();},
    "rich-rules-save"(a,v){(a.state.rules||={})[v]=a.$("project-instructions").value.trim();a.persist();a.back();},
    "rich-export"(a,v){download(a,a.state.chats.find(x=>x.id===v));},
    "rich-delete-yes"(a,v){const j=jobs.get(v);if(j)j.abort();a.state.chats=a.state.chats.filter(c=>c.id!==v);if(!a.state.chats.some(x=>!x.archived))a.state.chats.unshift({id:a.newId(),title:"新对话",project:"",messages:[]});a.openChat(a.state.active===v?a.state.chats.find(c=>!c.archived).id:a.state.active);},
    "rich-branch"(a,v){const c=a.current(),n={...structuredClone(c),id:a.newId(),title:c.title+" · 分支",messages:structuredClone(c.messages.slice(0,Number(v)+1)),archived:false};for(const k of ["mdCut","mdCondensed","mdCompressedAt","allowHome"])delete n[k];for(const m of n.messages){const t=taskFor(a,m);delete m.requestId;delete m.sourceRequest;if(m.pending){delete m.pending;m.failed=true;m.text="分支未继承进行中的请求，请重新生成。";}if(!t)continue;delete m.lifeTaskId;m.task={id:"reply-"+a.newId(),title:t.title||t.name,steps:[...t.steps],done:t.done,status:ended(t)?t.status:"已停止"};delete m.result;}a.state.chats.unshift(n);a.openChat(n.id);},
    "rich-speak"(a,v){speak(a,a.current().messages[Number(v)].text);a.back();},
    "rich-task-control"(a,v){const sep=v.lastIndexOf("|");control(a,v.slice(0,sep),v.slice(sep+1));},
    "rich-resume"(a,v){const t=taskFor(a,a.current().messages[Number(v)]);if(t)control(a,t.id,"resume");},
    "rich-regen"(a,v){
      const c=a.current(),from=retrySource(c,Number(v));if(!from)return;
      if(jobs.has(c.id)){a.toast("请先停止当前生成");return;}
      const input={...from,requestId:a.newId()};delete input.requestModel;
      if(window.pdModules.some(mod=>mod.beforeSend?.(a,input)===false))return;
      a.close();respond(a,input,from);a.persist();a.chat("bottom");
    },
    async "rich-clipboard"(a){try{a.$("share-text").value=await navigator.clipboard.readText();}catch{a.$("share-text").focus();a.toast("浏览器未允许读取，请直接粘贴");}},
    "rich-share"(a,v){const t=a.$("share-text").value.trim();if(!t)return;if(v==="记入记忆"){a.state.memories.push(t);a.persist();a.go("memory");}else{a.updateDraft({text:v==="提问"?t:`请${v}：\n${t}`});a.close();a.composer();}}
  });
  function init(a){
    for(const c of a.state.chats)for(const m of c.messages){
      if(m.role==="bot"&&!m.replyModel&&m.requestId){
        const source=c.messages[m.sourceIndex];
        if(source?.requestId===m.requestId)m.replyModel=window.pdModels.describeModel(a,source.requestModel);
      }
      if(m.pending){delete m.pending;m.failed=true;m.text="页面已重新打开，请重新生成回复。";}
      ensureTask(a,c,m);
    }
    a.$("phone-screen").addEventListener("input",e=>{if(e.target.id==="rich-query"){const box=a.$("rich-found"),c=a.state.chats.find(x=>x.id===box.dataset.cid);box.innerHTML=find(a,c,e.target.value);}});
    a.$("phone-screen").addEventListener("change",async e=>{
      if(e.target.id!=="local-attach")return;
      const file=e.target.files[0];if(!file)return;
      const kind=/\.(md|markdown)$/i.test(file.name)?"md":/\.txt$/i.test(file.name)?"txt":file.type.startsWith("image/")?"image":"document";
      if(!["md","txt"].includes(kind)){a.toast("请选择 Markdown 或 TXT 文件");return;}
      if(file.size>128*1024){a.toast("本地文字预览支持 128 KB 以内的文件");return;}
      const id=a.newId(),owner=a.current().id;
      try{const f={id,name:file.name,size:file.size,kind,text:await file.text()};if(a.current().id!==owner)return;a.updateDraft({attachment:f.name,file:f});a.close();a.composer();}catch{a.toast("未能读取文件，请重新选择");}
    });
  }
  (window.pdModules||=[]).push({titles,routes,actions,init,settled:ensureTask});
  window.pdRich={turn,respond,stop,busy:id=>jobs.has(id),render:text=>md.render(text),taskRefs,byTask,control};
})();
