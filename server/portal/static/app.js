(() => {
  "use strict";
  const $ = (id) => document.getElementById(id);
  const esc = (value) => String(value ?? "").replace(/[&<>"']/g, (ch) => ({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"}[ch]));
  const ico = (name, size = 18) => window.pdIcon(name, size);
  const key = "pangdu.mobile.v3";
  const colors = {"梅紫": "#623c73", "松绿": "#306155", "靛蓝": "#395779"};
  const chars = {dog: "胖嘟狗"};
  const modules = window.pdModules || [];
  const lookup = (group,id) => modules.map(m=>m[group]).find(dict=>dict && Object.hasOwn(dict,id))?.[id];
  const now = () => new Date().toLocaleTimeString("zh-CN", {hour:"2-digit",minute:"2-digit",hour12:false});
  const user = (text,time=now()) => ({role:"user",text,time});
  const bot = (text,time=now()) => ({role:"bot",text,time});
  let sequence=0;
  const newId=()=>window.crypto?.randomUUID?.() || Date.now().toString(36)+"-"+(++sequence);
  const blank=()=>({id:newId(),title:"新对话",project:"",messages:[]});
  const first=blank();
  const state={active:first.id,chats:[first],projects:[],provider:"",model:"",effort:"",character:"dog",assistant:"胖嘟",reduced:false,large:false,color:"梅紫",companion:false,mic:false,speaker:false,homePolicy:"每次询问",sendPolicy:"每次询问",channels:{},tools:{},skills:{},memories:[],memoryOn:true};
  let fresh=true;
  function migrate(old){
    for(const k of ["assistant","character","reduced","large","color","personal","companion","chatRead","memoryOn","rules","historyOpen"]) if(Object.hasOwn(old,k))state[k]=old[k];
    const starters={ac:"把客厅空调调到 26 度，开制冷。",notes:"帮我整理周会后的待办。",night:"睡前要检查什么？","price-sample":"帮我比较这三家的保温杯，算上运费。"};
    const starterTitles={ac:"客厅的空调",notes:"周会待办整理",night:"睡前检查","price-sample":"保温杯 · 三家到手价"};
    state.chats=old.chats.flatMap(c=>{
      if(!Array.isArray(c?.messages))return [];
      if(!Object.hasOwn(starters,c.id)||c.messages[0]?.text!==starters[c.id])return [c];
      const messages=c.messages.slice(c.messages[1]?.role==="bot"?2:1);
      if(!messages.length&&!c.draftText?.trim())return [];
      const firstUser=messages.find(m=>m.role==="user");
      const title=c.title!==starterTitles[c.id]?c.title:(firstUser?.text||firstUser?.attachment||c.draftText||"新对话").slice(0,16);
      return [{...c,title,messages}];
    });
    state.projects=(old.projects||[]).filter(p=>!["居家日常","工作笔记","消费比较"].includes(p)||state.chats.some(c=>c.project===p)||old.rules?.[p]||old.mobileSystem?.projects?.[p]?.prompt);
    state.memories=(old.memories||[]).filter(m=>m!=="客厅空调习惯设为 26°C。");
    if(state.personal?.memoryMeta){
      state.personal.memoryMeta=Object.fromEntries(Object.entries(state.personal.memoryMeta).filter(([,m])=>m?.text!=="客厅空调习惯设为 26°C。"));
    }
    if(old.mobileSystem){
      const {files,library,projects}=old.mobileSystem;
      state.mobileSystem={files,library,projects};
    }
    if(old.modelDesk){
      const {records,priceOverrides,imported}=old.modelDesk;
      state.modelDesk={records,priceOverrides,imported};
    }
    if(old.life) state.life=old.life;
    if(!state.chats.some(c=>!c.archived))state.chats.unshift(first);
    state.active=(state.chats.find(c=>c.id===old.active&&!c.archived)||state.chats.find(c=>!c.archived)).id;
  }
  try {
    const saved=JSON.parse(localStorage.getItem(key)||"null");
    if(saved?.chats?.some(c=>c.id===saved.active&&Array.isArray(c.messages))){Object.assign(state,saved);fresh=false;}
    else{const old=JSON.parse(localStorage.getItem("pangdu.prototype.mobile.2")||"null");if(Array.isArray(old?.chats)){migrate(old);fresh=false;}}
  } catch {}
  const current=()=>state.chats.find(c=>c.id===state.active);
  const drafts=new Map(),stack=[];
  let previousFocus,toastTimer,saveTimer,unmountIntro,historyTab="最近",search="",project="";
  const persist=()=>{clearTimeout(saveTimer);try{localStorage.setItem(key,JSON.stringify(state));return true;}catch{toast("本机存储不可用，本页改动尚未保存");return false;}};
  const getDraft=()=>drafts.get(state.active)||{text:current().draftText||"",attachment:""};
  const updateDraft=values=>{const draft={...getDraft(),...values};drafts.set(state.active,draft);if(Object.hasOwn(values,"text")){current().draftText=draft.text;clearTimeout(saveTimer);saveTimer=setTimeout(persist,420);}};
  window.addEventListener("pagehide",persist);
  const panel = () => stack[stack.length - 1];
  const drawerRoutes = new Set(["history", "personal"]);
  const sheetRoutes = new Set(["models","effort","attachment","dictation","project-create","chat-options","move","permission-choice","memory-add","confirm"]);
  const routeTitle = {
    history:"会话与项目",personal:"我的胖嘟",settings:"设置",models:"选择模型",effort:"推理强度",attachment:"添加附件",dictation:"语音转文字",call:"语音通话",
    "project-create":"新建项目","project-more":"管理项目","project-rename":"重命名项目","project-remove":"删除项目","chat-options":"对话管理",move:"移动到项目",tasks:"任务","task-detail":"任务详情",channels:"连接中心","channel-detail":"消息平台",
    tools:"MCP 工具","tool-detail":"工具详情",skills:"技能","skill-detail":"技能详情",usage:"用量",memory:"记忆","memory-add":"添加记忆",
    companion:"桌面陪伴",appearance:"外观",intro:"角色登场",connections:"模型连接","connection-detail":"模型连接详情",voice:"语音",permissions:"权限",
    "permission-choice":"操作授权",updates:"版本更新",confirm:"确认家电指令",remote:"智能家居",pair:"配对遥控器","usage-detail":"厂家用量"
  };
  function action(a, v = "") { return `data-a="${esc(a)}" data-v="${esc(v)}"`; }
  function iconButton(a, v, icon, label) {
    return `<button type="button" class="icon-button" ${action(a,v)} title="${esc(label)}" aria-label="${esc(label)}">${ico(icon)}</button>`;
  }
  function row(label, a, value = "", icon = "", sub = "", trailing = "", end = "chevron-right") {
    return `<button type="button" class="choice" ${action(a,value)}>${icon ? ico(icon) : ""}<span class="grow">${esc(label)}${sub ? `<small>${esc(sub)}</small>` : ""}</span>${trailing ? `<span class="trailing">${esc(trailing)}</span>` : ""}${end ? ico(end,15) : ""}</button>`;
  }
  const go = (label, route, icon, sub = "", trailing = "") => row(label, "go", route, icon, sub, trailing);
  const heading = (s) => `<h3 class="section-name">${esc(s)}</h3>`;
  const note = (s) => `<p class="panel-note">${esc(s)}</p>`;
  const solid = (label, a, v = "", icon = "") => `<button type="button" class="solid-button" ${action(a,v)}>${icon ? ico(icon,16) : ""}${esc(label)}</button>`;
  const link = (label, url, icon) => `<a class="choice" href="${url}">${ico(icon)}<span class="grow">${esc(label)}</span>${ico("chevron-right",15)}</a>`;
  const switchRow = (label, a, v, on, sub = "") => `<button type="button" class="choice" ${action(a,v)} role="switch" aria-checked="${on}"><span class="grow">${esc(label)}${sub ? `<small>${esc(sub)}</small>` : ""}</span><span class="toggle" aria-hidden="true"></span></button>`;
  const tabs = (options, active, a) => `<div class="segmented">${options.map(k => `<button type="button" ${action(a,k)} aria-pressed="${k === active}">${esc(k)}</button>`).join("")}</div>`;
  const portrait = () => modules.find(m=>m.portrait)?.portrait(api) || `<img src="./assets/${state.character === "dog" ? "dog" : "sister"}.png" alt="${esc(chars[state.character])}">`;
  function toast(text) {
    clearTimeout(toastTimer); const box = $("phone-toast"); box.textContent = text; box.classList.add("visible");
    toastTimer = setTimeout(() => box.classList.remove("visible"), 1700);
  }
  const turnHtml=(m,i)=>window.pdRich.turn(api,m,i);
  function applyPrefs() {
    document.body.style.setProperty("--plum", colors[state.color] || colors["梅紫"]);
    $("phone-screen").classList.toggle("less-motion",state.reduced);
    $("phone-screen").classList.toggle("large-type",state.large);
    modules.forEach(m=>m.applyPrefs?.(api));
  }
  function composer() {
    modules.forEach(m=>m.sync?.(api));
    const draft = getDraft();
    const field = $("chat-input"); field.value = draft.text; field.style.height = "auto"; field.style.height = `${Math.min(86,Math.max(34,field.scrollHeight))}px`;
    field.placeholder = `问问${state.assistant}，或交代一件事…`;
    $("attachment-preview").hidden = !draft.attachment;
    $("attachment-preview").innerHTML = draft.attachment ? `<div class="draft-file"><button type="button" class="attachment-chip" ${action("rich-file","draft")} aria-label="${esc(`预览 ${draft.attachment}`)}">${ico("paperclip",14)}<span>${esc(draft.attachment)}</span>${ico("chevron-right",12)}</button>${iconButton("remove-attachment","","x","移除附件")}</div>` : "";
    $("send").disabled = !draft.text.trim() && !draft.attachment;
    $("provider-summary").textContent = state.provider || "厂家";
    $("model-summary").textContent = state.model || "型号";
    $("effort-summary").textContent = state.effort ? `${state.effort}推理` : "推理";
    $("composer-extra").innerHTML=modules.map(m=>m.composer?.(api)||"").join("");
    $("read-toggle").innerHTML=ico(state.chatRead?"volume-2":"volume-x",16);
    $("read-toggle").setAttribute("aria-pressed",String(!!state.chatRead));
    const writing=window.pdRich?.busy(current().id);
    $("send").innerHTML=ico(writing?"square":"arrow-up",17);
    $("send").setAttribute("aria-label",writing?"停止生成":"发送消息");
    $("send").title=writing?"停止生成":"发送消息";
    if(writing) $("send").disabled=false;
  }
  function chat(scroll = "keep") {
    const c = current(), feed = $("chat-feed"), offset = feed.scrollTop;
    $("thread-project").hidden = !c.project;
    $("thread-project").innerHTML = `${ico("folder-open",13)}<span>${esc(c.project || "未分类")}</span>`;
    $("thread-title").textContent = c.title;
    if (c.messages.length) {
      feed.innerHTML = `<div class="day-rule">对话记录</div>${c.messages.map(turnHtml).join("")}`;
    } else if (feed.querySelector(".chat-welcome")?.dataset.role !== window.pdChatHome.role(api)) {
      feed.innerHTML = window.pdChatHome.render(api);
    } else {
      feed.querySelector("#welcome-title span").textContent = state.assistant;
    }
    composer(); applyPrefs();
    feed.scrollTop = scroll === "bottom" ? feed.scrollHeight : scroll === "top" ? 0 : offset;
    $("jump-latest").hidden=feed.scrollHeight-feed.clientHeight-feed.scrollTop<120;
  }
  function historyList() {
    const inTab = state.chats.filter(c => !!c.archived === (historyTab === "归档"));
    const q=search.trim().toLocaleLowerCase();
    const matches=c=>`${c.title} ${c.project||"未分类"} ${c.messages.map(m=>m.text).join(" ")}`.toLocaleLowerCase().includes(q);
    const item=(c,nested=false)=>`<div class="history-row${nested?" project-chat":""}">${row(c.title,"open-chat",c.id,"message-square",nested?"":c.project||"未分类","",c.id===state.active?"check":"")}${iconButton("chat-options",c.id,"ellipsis","管理"+c.title)}</div>`;
    if(historyTab!=="项目"){const list=inTab.filter(matches);return list.length?list.map(c=>item(c)).join(""):note("没有符合条件的对话。");}
    const open=state.historyOpen||[],groups=[...state.projects,...(inTab.some(c=>!c.project)?[""]:[])];
    const view=groups.map(name=>{
      const label=name||"未分类",all=inTab.filter(c=>(c.project||"")===name),rows=all.filter(matches),expanded=q?rows.length>0:open.includes(name);
      if(q&&!label.toLocaleLowerCase().includes(q)&&!rows.length)return "";
      return `<section class="project-tree"><div class="project-row"><button type="button" class="project-toggle" ${action("project",name)} aria-expanded="${expanded}" aria-label="${esc((expanded?"收起":"展开")+label)}">${ico(expanded?"chevron-down":"chevron-right",13)}${ico(expanded?"folder-open":"folder",16)}<b>${esc(label)}</b><small>${all.length}</small></button>${iconButton("project-new",name,"plus",`在${label}新建对话`)}${name?iconButton("project-more",name,"ellipsis",`管理${label}`):""}</div>${expanded?`<div class="project-children">${rows.length?rows.map(c=>item(c,true)).join(""):note("暂无对话")}</div>`:""}</section>`;
    }).join("");
    return `<div class="section-line">${heading("我的项目")}<button type="button" class="text-button" ${action("go","project-create")}>新建项目</button></div>${view||note(q?"没有符合条件的项目。":"暂无项目。")}`;
  }
  function validProject(name,old=""){
    if(!name||name.length>24){toast("请输入 1–24 字的项目名");return false;}
    if(["未分类","全部项目"].includes(name)||Object.hasOwn(Object.prototype,name)){toast("请换一个项目名");return false;}
    if(state.projects.some(n=>n!==old&&n.toLocaleLowerCase()===name.toLocaleLowerCase())){toast("已有同名项目");return false;}
    return true;
  }
  function changeGroup(old,name){
    if(!state.projects.includes(old))return false;
    state.projects=name?state.projects.map(k=>k===old?name:k):state.projects.filter(k=>k!==old);
    state.chats.forEach(c=>{if(c.project===old)c.project=name;});
    for(const map of [state.rules,state.mobileSystem?.projects])if(map&&Object.hasOwn(map,old)){if(name)map[name]=map[old];delete map[old];}
    for(const t of Object.values(state.life?.taskList||{}))if(t.project===old)t.project=name;
    for(const [k,skill] of Object.entries(state.life?.skills||{}))if(skill.scope===old){if(name)skill.scope=name;else {skill.scope="全部项目";skill.on=false;if(state.skills)state.skills[k]=false;}}
    state.historyOpen=[...new Set((state.historyOpen||[]).map(k=>k===old?name:k))];if(project===old)project=name;
    persist();chat();return true;
  }
  const shortcuts = [["设备","devices","smartphone"],["任务","tasks","list-checks"],["连接中心","channels","plug"],["生活","scenes","layout-grid"],["MCP 工具","tools","blocks"],["技能","skills","book-open"],["用量与费用","usage","chart-no-axes-column"]];
  function historyPage() {
    return `<div class="history-top">${solid("新对话","new-chat","","square-pen")}<label class="drawer-search">${ico("search",16)}<input id="history-search" type="search" placeholder="搜索对话或项目" aria-label="搜索对话或项目" value="${esc(search)}"></label>${tabs(["最近","项目","归档"],historyTab,"history-tab")}</div><div id="history-list" class="history-scroll">${historyList()}</div><div class="tool-grid">${shortcuts.map(([label,path,icon])=>`<button type="button" class="tool-shortcut" ${action("go",path)}>${ico(icon)}${label}</button>`).join("")}</div>`;
  }
  function bodyFor(route,v) {
    const impl=lookup("routes",route); if(impl)return impl(api,v);
    switch (route) {
      case "history": return historyPage();
      case "personal": return `<div class="profile-portrait">${portrait()}<strong>${esc(state.assistant)}</strong><small>${esc(chars[state.character])}</small></div>${go("桌面宠物","companion","paw-print")}${go("记忆","memory","notebook-pen")}${go("外观","appearance","palette")}${go("设置","settings","settings-2")}`;
      case "project-create": return `<label for="project-name" class="section-name">项目名称</label><input id="project-name" class="field" maxlength="24" placeholder="输入项目名称">${note("项目用来归集相关对话。")}${solid("创建项目","create-project")}`;
      case "project-more": return heading(v)+row("项目指令","project-rules",v,"sliders-horizontal")+row("重命名项目","project-edit-name",v,"pencil")+row("删除项目","project-remove-ask",v,"trash-2");
      case "project-rename": return `<label for="project-new-name" class="section-name">项目名称</label><input id="project-new-name" class="field" value="${esc(v)}" maxlength="24">${solid("保存","project-rename-save",v,"check")}`;
      case "project-remove": return heading(v)+note("对话将归入「未分类」，已归档的对话仍会保留。")+solid("删除项目","project-remove-now",v,"trash-2")+row("取消","back","","x");
      case "chat-options": {
        const c=state.chats.find(i=>i.id===v); return heading(c.title) + row("移动到项目","move-options",c.id,"folder") + row(c.archived?"恢复到最近":"归档对话","archive",c.id,"archive");
      }
      case "move": return [...state.projects,""].map(p=>row(p||"未分类","move-to",p,"folder")).join("");
      default: return "";
    }
  }
  function renderPanel(focus = true) {
    const overlay = $("screen-overlay"), entry = panel();
    unmountIntro?.();unmountIntro=null;
    if (!entry) {
      overlay.hidden = true; overlay.replaceChildren(); $("chat-app").inert = false;
      if (focus && previousFocus?.isConnected) previousFocus.focus({preventScroll:true});
      return;
    }
    const {route,v} = entry, isDrawer = drawerRoutes.has(route), isSheet = sheetRoutes.has(route);
    const kind = isDrawer ? `drawer${route==="personal"?" drawer-right":""}` : isSheet ? "sheet" : route==="intro"?"full-panel intro-screen":"full-panel";
    const name = lookup("titles",route) || (["tool-detail","skill-detail","channel-detail","connection-detail"].includes(route) ? v : routeTitle[route]);
    const backIcon = isDrawer || isSheet || stack.length === 1 ? "x" : "arrow-left";
    overlay.hidden = false; $("chat-app").inert = true;
    const body = bodyFor(route,v), previousRoute = overlay.dataset.route;
    overlay.dataset.route = route;
    if (previousRoute === route && window.pdPersona.updateStage(overlay,body,api)) return;
    overlay.innerHTML = `${isDrawer || isSheet ? '<div class="overlay-shade" data-a="back" aria-hidden="true"></div>' : ""}
      <section role="dialog" aria-modal="true" aria-labelledby="panel-name" class="panel ${kind}" tabindex="-1">
      ${route==="intro"?`<h2 id="panel-name" class="a11y">胖嘟登场。双击、长按两秒或按 Esc 跳过。</h2>`:`<div class="panel-head"><h2 id="panel-name">${esc(name)}</h2>${iconButton("back","",backIcon,backIcon==="x"?"关闭":"返回")}</div>`}
      <div class="panel-body"${route==="call"?' style="flex:1"':""}>${body}</div></section>`;
    if(route==="intro")unmountIntro=window.pdIntroPlayer.mount(overlay.querySelector(".intro-screen"),()=>{if(panel()===entry)back();},state.reduced||matchMedia("(prefers-reduced-motion: reduce)").matches);
    if (focus) overlay.querySelector(".panel").focus({preventScroll:true});
  }
  function show(route,v="",auto=false) {
    if (!stack.length) previousFocus = document.activeElement;
    if(!lookup("routes",route) && !["history","personal","chat-options","move","project-create","project-more","project-rename","project-remove"].includes(route))return;
    stack.push({route,v,auto}); renderPanel();
  }
  function closeAll(focus = true) { stack.length=0; renderPanel(focus); }
  function settled(c,m,requestId){if(!m||m.role!=="bot")return;m.requestId=requestId||m.requestId;if(m.requestId)modules.forEach(mod=>mod.settled?.(api,c,m));}
  function back() {
    stack.pop(); renderPanel();
  }
  function refresh() { persist(); chat(); renderPanel(); }
  function newChat(group) {
    const c={id:newId(),title:"新对话",project:group||"",messages:[]};
    state.chats.unshift(c); state.active=c.id; closeAll(false); persist(); chat("top"); $("chat-input").focus();
  }
  function openChat(id) {
    const c=state.chats.find(i=>i.id===id); if(!c) return;
    if (c.archived) { c.archived=false; toast("已恢复到最近对话"); }
    state.active=id; closeAll(false); persist(); chat("bottom");
  }
  function submit() {
    const c=current(), draft=getDraft(), text=draft.text.trim(), t=now();
    if(window.pdRich?.busy(c.id)){window.pdRich.stop(api);return;}
    if(!text&&!draft.attachment)return;
    if(!window.pdRich?.respond){toast("聊天未加载，草稿已保留");return;}
    const message={...user(text,t),attachment:draft.attachment,file:draft.file,requestId:newId()};
    if(modules.some(m=>m.beforeSend && m.beforeSend(api,message)===false))return;
    c.messages.push(message); modules.forEach(m=>m.sent?.(api,message));
    if(c.title==="新对话") c.title=(text || draft.attachment).slice(0,16);
    drafts.delete(c.id);delete c.draftText;
    window.pdRich.respond(api,message);persist();chat("bottom");
  }
  function handle(a,v,btn) {
    const impl=lookup("actions",a); if(impl){impl(api,v,btn);return;}
    switch(a) {
      case "jump-latest": $("chat-feed").scrollTop=$("chat-feed").scrollHeight; break;
      case "thread-menu": show("chat-options",current().id); break;
      case "project-rules": show("project-rules",v); break;
      case "chat-read-toggle": state.chatRead=!state.chatRead; if(!state.chatRead)window.speechSynthesis?.cancel(); persist();composer();break;
      case "go": show(v); break;
      case "back": back(); break;
      case "prompt": updateDraft({text:v}); composer(); $("chat-input").focus(); break;
      case "start-chat": newChat(current().project); break;
      case "new-chat": newChat(historyTab==="项目"?project:""); break;
      case "history-tab": historyTab=v;project="";renderPanel();break;
      case "project": {
        const opened=state.historyOpen||=[];const i=opened.indexOf(v);
        if(i>=0){opened.splice(i,1);if(project===v)project="";}else{opened.push(v);project=v;}
        search="";persist();renderPanel();break;
      }
      case "project-new": newChat(v);break;
      case "project-more": show("project-more",v);break;
      case "project-edit-name": show("project-rename",v);break;
      case "project-remove-ask": show("project-remove",v);break;
      case "project-rename-save": {
        const n=$("project-new-name").value.trim();if(!validProject(n,v))break;
        if(n!==v&&!changeGroup(v,n))break;stack.pop();if(panel()?.route==="project-more")stack.pop();renderPanel();toast("项目名称已保存");break;
      }
      case "project-remove-now": {
        if(!changeGroup(v,""))break;stack.pop();if(panel()?.route==="project-more")stack.pop();renderPanel();toast("对话已保留");break;
      }
      case "create-project": {
        const name=$("project-name").value.trim();if(!validProject(name))break;
        state.projects.push(name);historyTab="项目";project=name;search="";(state.historyOpen||=[]).push(name);persist();back();break;
      }
      case "open-chat": openChat(v); break;
      case "chat-options": show("chat-options",v); break;
      case "move-options": show("move",v); break;
      case "move-to": {const c=state.chats.find(i=>i.id===panel().v); c.project=v; stack.splice(-2); persist(); chat(); renderPanel(); toast(`已移至${v||"未分类"}`); break;}
      case "archive": {
        const c=state.chats.find(i=>i.id===v); c.archived=!c.archived;
        if(c.archived&&state.active===v) {
          let next=state.chats.find(i=>!i.archived); if(!next){next={id:newId(),title:"新对话",project:"",messages:[]};state.chats.unshift(next);}
          state.active=next.id;
        }
        persist(); chat("top"); back(); toast(c.archived?"已归档":"已恢复"); break;
      }
      case "remove-attachment": updateDraft({attachment:"",file:null}); composer(); break;
      case "forget": state.memories.splice(Number(v),1); refresh(); break;
      case "save-memory": {
        const m=$("memory-text").value.trim(); if(!m){toast("请输入记忆内容");break;}
        state.memories.push(m); persist(); back(); break;
      }
      case "pref": state[v]=!state[v]; refresh(); break;
      case "character": state.character=v; refresh(); break;
      case "color": state.color=v; refresh(); break;
      case "save-name": {
        const name=$("assistant-name").value.trim(); if(!name){toast("请输入助手名字");break;}
        state.assistant=name; chat(); persist(); toast("已保存名字"); break;
      }
    }
  }
  document.querySelectorAll("i[data-icon]").forEach(el=>{el.innerHTML=ico(el.dataset.icon);});
  $("phone-screen").addEventListener("click",evt=>{
    const btn=evt.target.closest("[data-a]"); if(btn) handle(btn.dataset.a,btn.dataset.v || "",btn);
  });
  $("phone-screen").addEventListener("input",evt=>{
    if(evt.target.id==="history-search"){search=evt.target.value; $("history-list").innerHTML=historyList();}
    if(evt.target.id==="chat-input"){updateDraft({text:evt.target.value}); const field=evt.target; field.style.height="auto"; field.style.height=`${Math.min(86,Math.max(34,field.scrollHeight))}px`; $("send").disabled=!window.pdRich?.busy(current().id)&&!field.value.trim()&&!getDraft().attachment;}
  });
  document.addEventListener("keydown",evt=>{
    if(evt.key==="Escape" && panel()){evt.preventDefault();back();return;}
    if(evt.key==="Tab" && panel()){
      const buttons=Array.from($("screen-overlay").querySelectorAll("button,a[href],input,select,textarea,summary,[tabindex='0']")).filter(x=>!x.disabled && x.getClientRects().length && !x.closest("[inert]"));
      if(!buttons.length)return;
      const first=buttons[0],last=buttons[buttons.length-1];
      if(evt.shiftKey && (document.activeElement===first || document.activeElement.classList.contains("panel"))){evt.preventDefault();last.focus();}
      if(!evt.shiftKey && document.activeElement===last){evt.preventDefault();first.focus();}
    }
  });
  $("compose").addEventListener("submit",evt=>{evt.preventDefault();submit();});
  $("chat-input").addEventListener("keydown",evt=>{if(evt.key==="Enter" && !evt.shiftKey && !evt.isComposing && evt.keyCode!==229){evt.preventDefault();submit();}});
  $("open-history").onclick=()=>{search="";show("history");};
  $("open-personal").onclick=()=>show("personal");
  $("dictate").hidden=!(window.SpeechRecognition || window.webkitSpeechRecognition);
  $("choose-model").onclick=()=>show("models");
  $("choose-effort").onclick=()=>show("effort");
  $("add-attachment").onclick=()=>show("attachment");
  $("dictate").onclick=()=>show("dictation");
  let edge=null;
  $("chat-app").addEventListener("touchstart",e=>{
    const box=$("chat-app").getBoundingClientRect(), touch=e.touches[0];
    const side=touch.clientX-box.left<22?"history":box.right-touch.clientX<22?"personal":"";
    edge=side?{x:touch.clientX,y:touch.clientY,side}:null;
  },{passive:true});
  $("chat-app").addEventListener("touchend",e=>{
    if(!edge||panel()) return;const p=e.changedTouches[0],dx=p.clientX-edge.x,dy=p.clientY-edge.y;
    if(Math.abs(dy)<36 && (edge.side==="history"?dx>48:dx < -48))show(edge.side);
    edge=null;
  },{passive:true});
  function deepLink() {
    const target=location.hash.slice(1); closeAll(false);
    if(target==="home") {show("remote");return;}
    if(target==="voice"||target==="call"){show("voice-settings");return;}
    if(target==="intro"){show("pet-entry");return;}
    if(target && (Object.hasOwn(routeTitle,target)||lookup("routes",target)) && !/-detail$/.test(target)){show(target);return;}
  }
  const api={state,fresh,current,settled,go:show,back,refresh,chat,persist,toast,esc,ico,row,heading,note,solid,switchRow,tabs,goRow:go,action,$,close:closeAll,composer,openChat,updateDraft,getDraft,now,newId,stack,
    chooseModel(p,m,e){Object.assign(state,{provider:p,model:m,effort:e});persist();composer();},
    newConversation(title,group,text,reply){const c={id:newId(),title,project:group||"",messages:[]};if(group&&!state.projects.includes(group))state.projects.push(group);state.chats.unshift(c);state.active=c.id;const rid=newId();if(text){const message={...user(text,now()),requestId:rid};c.messages.push(message);modules.forEach(mod=>mod.sent?.(api,message));}if(reply){const m=typeof reply==="string"?bot(reply,now()):reply;c.messages.push(m);settled(c,m,rid);}closeAll(false);persist();chat("bottom");return c;},
    download(name,text,type="text/plain;charset=utf-8"){const url=URL.createObjectURL(new Blob([text],{type})),a=document.createElement("a");a.href=url;a.download=name;a.click();setTimeout(()=>URL.revokeObjectURL(url),1000);}
  };
  $("chat-feed").addEventListener("scroll",()=>{const f=$("chat-feed");$("jump-latest").hidden=f.scrollHeight-f.clientHeight-f.scrollTop<120;},{passive:true});
  if(window.ResizeObserver)new ResizeObserver(entries=>{$("phone-screen").style.setProperty("--compose-height",`${entries[0].target.offsetHeight}px`);}).observe($("compose"));
  modules.forEach(m=>m.init?.(api));
  persist();chat(current().messages.length ? "bottom" : "top"); deepLink();
  window.addEventListener("hashchange",deepLink);
})();
