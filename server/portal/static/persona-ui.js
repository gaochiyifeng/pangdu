(() => {
  "use strict";
  const who={dog:"胖嘟狗"};
  const poseNames={idle:"待命",look:"观察",wave:"招手",walk:"散步",sit:"坐下",sleep:"趴下",peek:"探头"};
  const cats=["资料","偏好","事实","事件","约定","小事"];
  const palettes={"梅紫":"#5a36cc","清华紫":"#660874","复旦紫":"#663a82","松绿":"#306155","靛蓝":"#395779"};
  const defaults={theme:"system",customColor:"#623c73",style:"自然",petSize:200,pace:1,movement:56,duration:5,interval:5,auto:true,paused:false,pose:"idle",surface:"overlay",quiet:false,start:"22:00",end:"07:00",hideTask:true,restX:50,restY:70,reach:70,introMode:"follow",voice:"",rate:1,pitch:1,voiceLang:"zh",memoryMeta:{},memoryFilter:"全部",memoryArchive:false,nicknames:{},avatars:{}};
  const animPoses=["idle","look","walk","sit","peek","wave","sleep"];
  const plain=v=>v!==null && typeof v==="object"&&!Array.isArray(v);
  const memoryId=()=>window.crypto?.randomUUID?.()||`${Date.now().toString(36)}${Math.random().toString(36).slice(2,9)}`;
  let voiceList=[],wired=false,walkTimer,lastPet=null,petClock=0,cycle=0,floatingClock=0,floatingCycle=0;
  const defaultAvatar=()=>"./assets/pangdu-pup.webp";
  function avatar(a,id){
    const image=prefs(a).avatars[id];
    return typeof image==="string"&&/^data:image\/png;base64,[a-z0-9+/=]+$/i.test(image)?image:defaultAvatar(id);
  }
  const artwork=(id,pose)=>`./assets/persona-dog-${Object.hasOwn(poseNames,pose)?pose:"idle"}.webp`;
  function prefs(a){
    if(!plain(a.state.personal)) a.state.personal={};
    const p=a.state.personal;
    for(const [k,v] of Object.entries(defaults)) if(!Object.hasOwn(p,k))p[k]=typeof v==="object"?structuredClone(v):v;
    if(!plain(p.avatars))p.avatars={};
    if(!plain(p.nicknames))p.nicknames={};
    if(!Object.hasOwn(who,a.state.character))a.state.character="dog";
    return p;
  }
  function portrait(a){const id=a.state.character;return `<img src="${avatar(a,id)}" class="persona-avatar avatar-${id}" alt="${a.esc(who[id])}">`;}
  function ch(a,txt,act,v,selected,icon=""){
    return `<button type="button" ${a.action(act,v)} class="p-chip" aria-pressed="${!!selected}">${icon?a.ico(icon,15):""}${a.esc(txt)}</button>`;
  }
  function chips(a,opts,key,where="p-set"){const p=prefs(a);return `<div class="p-chips">${Object.entries(opts).map(([v,l])=>ch(a,l,where,`${key}:${v}`,p[key]===v)).join("")}</div>`;}
  const sw=(a,label,k,sub="")=>a.switchRow(label,"p-toggle",k,!!prefs(a)[k],sub);
  function field(a,label,key,{type="text",max=80,placeholder="",value,step,min,limit}={}){
    const val=value??prefs(a)[key];
    return `<label class="p-field"><span>${a.esc(label)}</span><input data-p-field="${a.esc(key)}" type="${type}" value="${a.esc(val??"")}" maxlength="${max}" ${min!=null?`min="${min}"`:""} ${limit!=null?`max="${limit}"`:""} ${step?`step="${step}"`:""} placeholder="${a.esc(placeholder)}"></label>`;
  }
  const formatNum=x=>String(Math.round(Number(x)*100)/100);
  function slider(a,label,k,min,max,step,unit){const v=prefs(a)[k];return `<label class="p-range"><span>${a.esc(label)}<output for="p-${k}">${formatNum(v)}${a.esc(unit)}</output></span><input id="p-${k}" type="range" min="${min}" max="${max}" step="${step}" value="${v}" data-p-range="${k}" data-unit="${a.esc(unit)}"></label>`;}
  function select(a,label,key,choices){return `<label class="p-select"><span>${a.esc(label)}</span><select data-p-field="${a.esc(key)}">${Object.entries(choices).map(([v,n])=>`<option value="${a.esc(v)}" ${String(prefs(a)[key])===v?"selected":""}>${a.esc(n)}</option>`).join("")}</select></label>`;}
  const empty=(a,t)=>`<p class="p-empty">${a.esc(t)}</p>`;
  const htmlTitle=(a,name)=>a.heading(name);
  function quietNow(p){if(!p.quiet || p.start===p.end)return false;const t=new Date();const now=`${String(t.getHours()).padStart(2,"0")}:${String(t.getMinutes()).padStart(2,"0")}`;return p.start<p.end?now>=p.start&&now<p.end:now>=p.start||now<p.end;}
  function stageVars(p){return `--p-size:${Math.round(73+p.petSize*.31)}px;--p-speed:${formatNum(3.4/p.pace)}s;--p-drift:${Math.round(p.movement*.33)}px;--p-reach:${p.reach/100};--p-x:${p.restX}%;--p-y:${p.restY}%`;}
  const dogPoses = {idle:"idle",look:"sniff",peek:"sniff",walk:"walk",wave:"jump",sleep:"rest",sit:"idle"};
  const dogMoves = {idle:"待命",look:"嗅一嗅",walk:"散步",wave:"跳起来",sleep:"趴下"};
  function dogPlayer(a,p) {
    const paused = p.paused || quietNow(p) || a.state.reduced;
    return `<pangdu-pet role="img" aria-label="胖嘟狗" ${paused?"paused":""} ${p.auto?"":`pose="${dogPoses[p.pose]||"idle"}"`}><img class="pet-cover" src="./assets/pangdu-pup.webp" alt=""></pangdu-pet>`;
  }
  function syncDog(pet,p) {
    for(const [key,value] of Object.entries({speed:p.pace,range:p.movement/100,duration:p.duration,interval:p.interval})){
      if(pet.getAttribute(key)!==String(value))pet.setAttribute(key,value);
    }
  }
  // A settings refresh can change the labels around a paused dog. Keep its
  // canvas connected so that the frame the user paused stays on the screen.
  function updateStage(panel,html,a) {
    const stage = panel.querySelector('[data-p-stage="dog"]');
    if (!stage || a.state.character !== "dog") return false;
    const incoming = document.createElement("template");
    incoming.innerHTML = html;
    const next = incoming.content.querySelector('[data-p-stage="dog"]');
    if (!next) return false;
    stage.className = next.className;
    stage.style.cssText = next.style.cssText;
    stage.dataset.pPose = next.dataset.pPose;
    const actor = stage.querySelector(".p-actor-hit");
    const label = next.querySelector(".p-actor-hit").title;
    actor.title = label;
    actor.setAttribute("aria-label",label);
    stage.querySelector(".p-status").replaceWith(next.querySelector(".p-status"));
    const play = stage.querySelector(".p-stage-play");
    play.title = label;
    play.setAttribute("aria-label",label);
    play.replaceChildren(...next.querySelector(".p-stage-play").childNodes);
    const player = actor.querySelector("pangdu-pet");
    const nextPlayer = next.querySelector("pangdu-pet");
    player.toggleAttribute("paused",nextPlayer.hasAttribute("paused"));
    if (!nextPlayer.hasAttribute("pose")) player.removeAttribute("pose");
    else if (player.getAttribute("pose") !== nextPlayer.getAttribute("pose")) player.setAttribute("pose",nextPlayer.getAttribute("pose"));
    syncDog(player,prefs(a));
    // Only the controls below the live stage are replaced.
    const active = document.activeElement;
    while (stage.nextSibling) stage.nextSibling.remove();
    while (next.nextSibling) stage.parentNode.append(next.nextSibling);
    if (!active.isConnected && active.dataset.a) {
      [...stage.parentNode.querySelectorAll("[data-a]")].find(el=>el.dataset.a===active.dataset.a && el.dataset.v===active.dataset.v)?.focus({preventScroll:true});
    }
    return true;
  }
  function petStage(a){const s=a.state,p=prefs(a),paused=p.paused||quietNow(p);
    return `<div class="p-stage ${p.surface==="wallpaper"?"p-wallpaper":""} ${paused?"p-paused":""}" style="${stageVars(p)}" data-p-stage="${s.character}" data-p-pose="${p.pose}">
      <div class="p-ground"></div><span class="p-status"><i></i>${paused?(p.paused?"已暂停":"安静时段"):p.auto?"自主活动":"手动互动"}</span>
      <div class="p-room-icons" aria-hidden="true">${["calendar-days","camera","notebook-pen"].map(i=>`<i>${a.ico(i,16)}</i>`).join("")}</div>
      <button type="button" class="p-actor-hit" ${a.action("p-pause","")} title="${paused?"继续活动":"暂停活动"}" aria-label="${paused?"继续活动":"暂停活动"}">${s.character==="dog"?dogPlayer(a,p):`<span class="p-actor-drift"><img class="p-actor" src="${artwork(s.character,p.pose)}" alt="${who[s.character]}${poseNames[p.pose]||""}"></span>`}</button>
      <button type="button" class="p-stage-play" ${a.action("p-pause","")} aria-label="${paused?"继续活动":"暂停活动"}" title="${paused?"继续活动":"暂停活动"}">${a.ico(paused?"play":"pause",15)}</button></div>`;}
  function companion(a){const p=prefs(a),s=a.state;return `<div class="p-ui">${petStage(a)}
    <div class="p-characters">${Object.entries(who).map(([id,n])=>`<button type="button" ${a.action("p-character",id)} aria-pressed="${s.character===id}"><span><img src="${avatar(a,id)}" class="avatar-${id}" alt=""></span><b>${n}</b>${s.character===id?a.ico("check",12):""}</button>`).join("")}</div>
    ${a.switchRow("聊天悬浮宠物","p-root","companion",s.companion,"在当前聊天页面显示角色")}
    ${slider(a,"宠物大小","petSize",100,360,10,"")}
    ${a.goRow("互动与活动","pet-motion","paw-print","",p.paused?"已暂停":p.auto?"自主":"手动")}
    ${a.goRow("显示位置","pet-display","layers","",p.surface==="wallpaper"?"仅角色设置":"聊天页面")}
    ${a.goRow("登场动画","pet-entry","sparkles","","手动预览")}
    ${a.goRow("聊天称呼","pet-bond","heart")}${a.goRow("角色头像","pet-studio","image-plus")}</div>`;}
  function petMotion(a){const p=prefs(a),dog=a.state.character==="dog";return `<div class="p-ui">${petStage(a)}${a.heading("互动")}<div class="p-chips">${Object.entries(dog?dogMoves:poseNames).map(([k,n])=>ch(a,n,"p-pose",k,p.pose===k&&(!dog||!p.auto))).join("")}</div>${sw(a,"自主活动","auto")}${slider(a,"活动幅度","movement",0,100,5,"%")}${slider(a,"移动速度","pace",dog ? .5 : .25,2,.25," 倍")}${slider(a,"动作时长","duration",2,30,1," 秒")}${slider(a,"休息间隔","interval",1,60,1," 秒")}${sw(a,"安静时段","quiet")}${p.quiet?field(a,"开始","start",{type:"time"})+field(a,"结束","end",{type:"time"}):""}</div>`;}
  function petDisplay(a){const p=prefs(a);return `<div class="p-ui">${petStage(a)}${a.heading("显示位置")}${chips(a,{overlay:"聊天页面",wallpaper:"仅角色设置"},"surface")}${p.surface==="wallpaper"?slider(a,"休息点 · 横向","restX",10,90,1,"%")+slider(a,"休息点 · 纵向","restY",35,90,1,"%")+slider(a,"活动范围","reach",10,100,5,"%"):sw(a,"等待模型回复时隐藏","hideTask")}${a.goRow("Android 悬浮窗设置","permissions","shield-check")}</div>`;}
  function petEntry(a){return `<div class="p-ui">${select(a,"预览角色","introMode",{follow:"跟随当前角色",...who})}${a.solid("预览登场","go","intro","play")}</div>`;}
  function intro(a){
    const p=prefs(a),id=Object.hasOwn(who,p.introMode)?p.introMode:a.state.character;
    const layersHtml=id==="dog"?`<pangdu-pet role="img" aria-label="胖嘟狗" ${a.state.reduced?"paused":""}><img class="pet-cover" src="./assets/pangdu-pup.webp" alt="" fetchpriority="high"></pangdu-pet>`:`<img class="pd-model pd-model-white" src="./assets/rig-white-${id}.webp" width="512" height="588" fetchpriority="high" alt="${who[id]}白模"><img class="pd-model pd-model-color" src="./assets/rig-base-${id}.webp" width="512" height="588" fetchpriority="high" alt="${who[id]}">`;
    const landscape={
      sister:`<path fill="#e9dedf" d="M0 0h141Q82 117 0 149z"/><path fill="#f2e6e2" d="M0 526q107-53 281-28 73 10 139-18v320H0z"/><path fill="#e5dbd9" d="M0 566q106-47 223-33t197-15v282H0z"/><path fill="none" stroke="#c5b4b5" d="M-8 572q142-50 271-36 99 8 177-24"/><g transform="translate(420 12)" fill="none" stroke="#aa939e" stroke-linecap="round"><path d="M14 4q-46 31-77 92t-91 98m99-113q-32 10-54 42m26 7q6 19 1 37"/><g fill="#cbb9c1" stroke="none"><path d="M-59 86q-20-4-27 6 18 5 27-6m-28 45q-18-6-28 1 14 8 28-1m-24 24q-17 0-22 10 15 0 22-10m11-30q-16 2-17 12 13-3 17-12m19 19q9 8 5 18-8-5-5-18"/></g></g>`,
      dog:`<path fill="#e0ece2" d="M0 400q108-63 223-4t197-16v420H0z"/><path fill="#d2e3d6" d="M0 506q77-46 211-9t209-9v312H0z"/><path fill="#e9ebdc" d="M0 569q95-43 223-20t197-6v257H0z"/><path fill="none" stroke="#b3c7af" d="M-10 574q122-43 236-21 105 16 210-11"/><g fill="none" stroke="#8ca997" stroke-linecap="round"><path d="M28 515q4-17 1-26m0 20q-8-8-13-8m15 2q7-11 11-14m310 6q4-14 2-23m-2 17q-7-10-12-11m13 9q6-8 10-9"/></g>`,
      classic:`<path fill="#e4dfea" d="M28 0h364v479q-182 73-364 0z"/><path fill="#ede9f0" d="M70 0h280v477q-139 50-280 0z"/><path fill="#dfd8e5" d="M0 544q128-28 250-18t170-10v284H0z"/><path fill="none" stroke="#bdb0c6" d="M-10 554q154-27 280-20 88 4 166-13"/><g class="pd-film-curtain"><path fill="#bfb0c9" d="M0 0h170C171 182 107 328 15 402l14 103-29 47z"/><path fill="none" stroke="#a693b2" d="M122-6C139 144 95 296 9 397m3 1c13-10 17-15 21-23"/></g><g class="pd-film-curtain pd-film-curtain-r"><path fill="#cbbfd3" d="M420 0H252c-2 176 60 318 149 393l-8 119 27 34z"/><path fill="none" stroke="#af9db9" d="M307-7c-19 156 33 304 101 398m-5-1-25-27"/></g>`
    };
    const accent=id==="sister"?`<svg class="pd-film-butterfly" viewBox="0 0 38 28"><g fill="#a57598"><path d="M19 20C7 19 1 7 6 3c5-3 12 5 14 12C26 2 37 5 33 13c-2 4-8 8-14 8Z"/><path fill="#d0aaba" d="M19 20c-5 5-12 4-12 0 0-3 5-5 11-3 4-3 9-2 9 1 0 4-4 6-8 2Z"/></g></svg>`:id==="dog"?`<svg class="pd-film-paws" viewBox="0 0 110 42"><defs><g id="pd-film-paw"><ellipse ry="4" rx="5.5" cx="0" cy="3"/><circle cx="-6" cy="-2" r="2"/><circle cx="-2" cy="-5" r="2.2"/><circle cx="3.3" cy="-4" r="2.1"/></g></defs><g fill="#87a38e"><use href="#pd-film-paw" transform="translate(15 28) rotate(40) scale(.8)"/><use href="#pd-film-paw" transform="translate(44 14) rotate(47) scale(.9)"/><use href="#pd-film-paw" transform="translate(76 23) rotate(49)"/></g></svg>`:`<div class="pd-film-petals"><i></i><i></i><i></i></div>`;
    return `<div class="pd-film" data-role="${id}" data-character="${id}" role="img" aria-label="胖嘟，${who[id]}登场"><div class="pd-film-set" aria-hidden="true"><svg class="pd-film-land" viewBox="0 0 420 800" preserveAspectRatio="xMidYMid slice">${landscape[id]}</svg>${accent}<div class="pd-film-cast"><div class="pd-film-performer">${layersHtml}</div></div></div><div class="pd-film-brand" aria-hidden="true"><div><img src="./assets/pangdu-app.svg" width="43" height="43" alt=""><strong>胖嘟</strong></div></div></div>`;
  }
  function bond(a){const p=prefs(a),id=a.state.character;return `<div class="p-ui">${field(a,`${who[id]}对你的称呼`,"nickname",{value:p.nicknames[id]||"",max:14,placeholder:"你的昵称"})}${a.note("下次发送消息时，此称呼会随对话发送给所选模型。")}</div>`;}
  const fileButton=(a,label,id,accept,multiple=false)=>`<label class="p-upload">${a.ico("upload",16)}${a.esc(label)}<input data-p-file="${id}" type="file" accept="${accept}" ${multiple?"multiple":""}></label>`;
  function studio(a){
    const p=prefs(a),id=a.state.character;
    return `<div class="p-ui"><div class="profile-portrait">${portrait(a)}<strong>${who[id]}</strong></div>${fileButton(a,"选择角色头像","avatar","image/png,image/jpeg,image/webp")}${a.note("可选择 4 MB 以内的 PNG、JPEG 或 WebP。头像保存在当前浏览器，显示在个人页和角色列表。")}${p.avatars[id]?a.row("恢复默认头像","p-reset-asset","","rotate-ccw"):""}</div>`;
  }
  function appearance(a){const p=prefs(a),s=a.state;return `<div class="p-ui">${field(a,"助手名字","assistant",{value:s.assistant,max:18})}${a.heading("主题")}${chips(a,{system:"跟随系统",light:"浅色",dark:"深色"},"theme")}
    <div class="p-swatches">${Object.entries(palettes).map(([name,c])=>`<button type="button" ${a.action("p-color",name)} aria-pressed="${s.color===name}"><i style="background:${c}">${s.color===name?a.ico("check",12):""}</i>${name}</button>`).join("")}</div>
    <label class="p-color"><span>自定义主题色</span><input aria-label="自定义主题色" type="color" value="${a.esc(p.customColor)}" data-p-field="customColor"></label>
    ${select(a,"回答风格","style",{"自然":"自然","简洁":"简洁","详细":"详细"})}${a.switchRow("较大字号","p-root","large",s.large)}${a.switchRow("减少动态效果","p-root","reduced",s.reduced)}${a.row("恢复默认配色","p-color","梅紫","rotate-ccw")}</div>`;}
  function readVoices(){try{voiceList=window.speechSynthesis?.getVoices()||[];}catch{voiceList=[];}}
  const hasVoiceInput=()=>!!(window.SpeechRecognition||window.webkitSpeechRecognition);
  const hasReadout=()=>!!(window.speechSynthesis&&window.SpeechSynthesisUtterance);
  let listening=null,dictText="",dictStatus="";
  function resetDictation(){
    const previous=listening;
    listening=null;dictText="";dictStatus="";
    if(previous)try{previous.abort();}catch{}
  }
  function dictation(a){
    if(!hasVoiceInput())return a.note("此浏览器没有提供语音识别。");
    return a.note("识别结果可以检查和修改，确认后加入聊天草稿。")+
      `<p id="p-dict-status" role="status">${a.esc(dictStatus)}</p><label class="p-stack">识别文字<textarea id="p-dict-text" rows="3" ${listening?"readonly":""}>${a.esc(dictText)}</textarea></label>`+
      (listening?a.solid("结束录音","p-dict-stop","","square"):a.solid("开始录音","p-dict-start","","mic")+a.row("加入草稿","p-dict-add","","pencil"));
  }
  function startDictation(a){
    if(listening||!hasVoiceInput())return;
    const entry=a.stack.at(-1),owner=a.current().id,prior=a.$("p-dict-text").value.trim();
    const recognition=new (window.SpeechRecognition||window.webkitSpeechRecognition)();
    const active=()=>listening===recognition&&entry===a.stack.at(-1)&&owner===a.current().id;
    recognition.lang="zh-CN";recognition.interimResults=true;recognition.continuous=false;
    listening=recognition;dictText=prior;dictStatus="正在请求麦克风…";
    recognition.onstart=()=>{if(active()){dictStatus="正在听…";a.$("p-dict-status").textContent=dictStatus;}};
    recognition.onresult=e=>{
      if(!active())return;
      const transcript=Array.from(e.results,r=>r[0]?.transcript||"").join("").trim();
      dictText=[prior,transcript].filter(Boolean).join("\n");
      a.$("p-dict-text").value=dictText;
    };
    let error=false;
    recognition.onerror=e=>{
      if(!active())return;
      error=true;
      dictStatus=({"not-allowed":"麦克风权限未获允许。","no-speech":"没有识别到语音。","audio-capture":"未能打开录音设备。",network:"语音识别服务连接失败。"})[e.error]||"语音识别已中断。";
      a.$("p-dict-status").textContent=dictStatus;
    };
    recognition.onend=()=>{
      if(!active())return;
      listening=null;
      if(!error)dictStatus=dictText===prior?"没有识别到新的文字。":"录音已结束，可检查识别结果。";
      a.refresh();
    };
    try{recognition.start();a.refresh();}catch{resetDictation();dictText=prior;dictStatus="无法启动语音识别。";a.refresh();}
  }
  function voice(a){const p=prefs(a);
    const input=hasVoiceInput()?a.goRow("语音输入","dictation","mic"):a.note("此浏览器没有提供语音识别。");
    const readout=hasReadout()?a.goRow("音色与语速","voice-sound","volume-2","",p.voice||"系统默认")+a.switchRow("普通回复自动朗读","p-root","chatRead",!!a.state.chatRead)+a.row("停止播报","p-speech-stop","","square"):a.note("此浏览器没有提供系统朗读。");
    return `<div class="p-ui">${input}${readout}${a.goRow("麦克风权限","permissions","shield-check")}</div>`;
  }
  function voiceSound(a){const p=prefs(a);readVoices();const voices=voiceList.filter(v=>p.voiceLang==="all"||/^zh|^cmn|^yue/i.test(v.lang));return `<div class="p-ui">${select(a,"音色范围","voiceLang",{zh:"中文",all:"所有语言"})}${select(a,"音色","voice",Object.fromEntries([["","系统默认"],...voices.map(v=>[v.name,`${v.name} · ${v.lang}`])]))}${voices.length?"":a.note("此浏览器暂未提供可选音色。")}${slider(a,"语速","rate",.5,2,.1," 倍")}${slider(a,"音调","pitch",.5,2,.1," 倍")}<div class="p-inline">${a.solid("试听","p-play-speech","","volume-2")}${a.row("停止","p-speech-stop","","square","","","")}</div>${a.row("刷新系统音色","p-voices-refresh","","refresh-cw")}</div>`;}
  function records(a){const s=a.state,p=prefs(a);if(!Array.isArray(s.memories))s.memories=[];if(!plain(p.memoryMeta))p.memoryMeta={};for(const t of s.memories){const exists=Object.values(p.memoryMeta).some(m=>m.text===t);if(!exists){const id=memoryId();p.memoryMeta[id]={id,text:t,kind:"偏好",pinned:false,archived:false};}}return Object.values(p.memoryMeta);}
  function syncMemory(a){a.state.memories=Object.values(prefs(a).memoryMeta).filter(m=>!m.archived).map(m=>m.text);}
  function memory(a){const p=prefs(a),items=records(a).filter(m=>!!m.archived===!!p.memoryArchive&&(p.memoryFilter==="全部"||p.memoryFilter===m.kind)).sort((x,y)=>Number(y.pinned)-Number(x.pinned));return `<div class="p-ui">${a.switchRow("聊天使用记忆","p-root","memoryOn",a.state.memoryOn)}<div class="p-search">${a.ico("search",15)}<input type="search" data-p-search placeholder="搜索记忆" aria-label="搜索记忆"></div><div class="p-memory-tabs">${ch(a,"使用中","p-memory-scope","active",!p.memoryArchive)}${ch(a,"已归档","p-memory-scope","archived",p.memoryArchive)}<select aria-label="记忆分类" data-p-field="memoryFilter">${["全部",...cats].map(c=>`<option ${p.memoryFilter===c?"selected":""}>${c}</option>`).join("")}</select></div><div class="p-memory-list">${items.map(m=>`<button type="button" class="choice" data-p-memory="${a.esc(m.text.toLocaleLowerCase())}" ${a.action("p-edit-memory",m.id)}>${a.ico(m.pinned?"pin":"notebook-pen",16)}<span class="grow">${a.esc(m.text)}<small>${a.esc(m.kind)}</small></span>${a.ico("chevron-right",15)}</button>`).join("")}<p class="p-empty" data-p-no-memory ${items.length?"hidden":""}>没有符合条件的记忆。</p></div>${a.solid("添加记忆","p-edit-memory","","plus")}${a.goRow("备份与恢复","memory-backup","archive")}</div>`;}
  function memoryEdit(a,id){const m=prefs(a).memoryMeta[id];return `<div class="p-ui"><label class="p-stack">内容<textarea id="p-memory-text" rows="3" maxlength="1000" placeholder="想让胖嘟记住什么？">${a.esc(m?.text||"")}</textarea></label><label class="p-select"><span>分类</span><select id="p-memory-kind">${cats.map(c=>`<option ${c===(m?.kind||"偏好")?"selected":""}>${c}</option>`)}</select></label>${a.solid("保存记忆","p-save-memory",id,"check")}${m?a.row(m.pinned?"取消置顶":"置顶","p-pin-memory",id,"pin")+a.row(m.archived?"从归档恢复":"归档","p-archive-memory",id,"archive")+a.row("删除记忆","p-delete-confirm",id,"trash-2"):""}</div>`;}
  function backup(a){return `<div class="p-ui">${a.row("导出记忆备份","p-export","","download")}${fileButton(a,"导入 JSON 备份","backup",".json,application/json")}${a.row("清空所有记忆","p-delete-confirm","*","trash-2")}</div>`;}
  const routes={companion,"pet-motion":petMotion,"pet-display":petDisplay,"pet-entry":petEntry,"pet-bond":bond,"pet-studio":studio,intro,appearance,voice,"voice-settings":voice,"voice-sound":voiceSound,memory,"memory-add":memoryEdit,"p-memory-edit":memoryEdit,"memory-backup":backup,"p-memory-confirm":(a,id)=>`<div class="p-ui">${a.note(id==="*"?"会清空所有使用中和已归档的记忆。":"删除后无法撤销。")}${a.solid("确认删除","p-delete-memory",id,"trash-2")}${a.row("保留记忆","back","","undo-2")}</div>`};
  function speak(a,text){readVoices();if(!window.speechSynthesis||!window.SpeechSynthesisUtterance){a.toast("此浏览器不支持系统朗读");return;}const p=prefs(a),u=new SpeechSynthesisUtterance(text);u.voice=voiceList.find(x=>x.name===p.voice)||voiceList.find(x=>/^zh|^cmn/i.test(x.lang))||null;u.lang=u.voice?.lang||"zh-CN";u.rate=p.rate;u.pitch=p.pitch;u.onerror=e=>{if(!["interrupted","canceled"].includes(e.error))a.toast("系统未能播放此音色");};speechSynthesis.cancel();speechSynthesis.speak(u);}
  window.pdPersonaSpeak=speak;
  function setSpeech(a){speak(a,`你好，我是${a.state.assistant}。今天想先做什么？`);}
  const rootKeys=new Set(["companion","reduced","large","memoryOn","chatRead"]);
  const actions={
    "p-dict-start":startDictation,
    "p-dict-stop":()=>{if(listening)try{listening.stop();}catch{}},
    "p-dict-add":a=>{
      const result=a.$("p-dict-text")?.value.trim();
      if(!result){a.toast("请先录音或输入文字");return;}
      a.updateDraft({text:[a.getDraft().text,result].filter(Boolean).join("\n")});resetDictation();
      a.close(false);a.composer();a.$("chat-input")?.focus();
    },
    "p-set":(a,v)=>{const [k,x]=v.split(":");if(Object.hasOwn(defaults,k)){prefs(a)[k]=x;a.refresh();}},
    "p-character":(a,v)=>{if(!Object.hasOwn(who,v)||a.state.character===v)return;a.state.character=v;prefs(a).pose="idle";cycle=0;a.chat();a.refresh();},
    "p-root":(a,k)=>{if(rootKeys.has(k)){a.state[k]=!a.state[k];if(k==="chatRead"){if(!a.state[k])window.speechSynthesis?.cancel();a.composer();}a.refresh();}},
    "p-toggle":(a,k)=>{const p=prefs(a);if(typeof p[k]==="boolean"){p[k]=!p[k];a.refresh();}},
    "p-pause":(a)=>{const p=prefs(a);if(quietNow(p)&&!p.paused){a.toast("当前为安静时段，可在活动设置中调整");return;}p.paused=!p.paused;a.refresh();},
    "p-pose":(a,v)=>{if(Object.hasOwn(poseNames,v)){const p=prefs(a);p.pose=v;p.paused=false;cycle=0;if(a.state.character==="dog")p.auto=false;a.refresh();}},
    "p-color":(a,v)=>{if(Object.hasOwn(palettes,v)){a.state.color=v;a.refresh();}},
    "p-reset-asset":(a)=>{delete prefs(a).avatars[a.state.character];a.chat();a.refresh();},
    "p-play-speech":setSpeech,"p-speech-stop":(a)=>{window.speechSynthesis?.cancel();a.toast("已停止播报");},"p-voices-refresh":(a)=>{readVoices();a.refresh();},
    "p-memory-scope":(a,v)=>{prefs(a).memoryArchive=v==="archived";a.refresh();},"p-edit-memory":(a,id)=>a.go("p-memory-edit",id),
    "p-save-memory":(a,id)=>{const p=prefs(a),text=a.$("p-memory-text").value.trim(),kind=a.$("p-memory-kind").value;if(!text){a.toast("请先填写记忆");return;}const dup=records(a).some(m=>m.id!==id&&m.text===text);if(dup){a.toast("已有相同的记忆");return;}const old=p.memoryMeta[id]||{id:memoryId(),pinned:false,archived:false};p.memoryMeta[old.id]={...old,text,kind:cats.includes(kind)?kind:"偏好"};syncMemory(a);a.persist();a.back();a.toast("记忆已保存");},
    "p-pin-memory":(a,id)=>{const m=prefs(a).memoryMeta[id];if(m){m.pinned=!m.pinned;a.persist();a.back();}},"p-archive-memory":(a,id)=>{const m=prefs(a).memoryMeta[id];if(m){m.archived=!m.archived;syncMemory(a);a.persist();a.back();}},
    "p-delete-confirm":(a,id)=>a.go("p-memory-confirm",id),
    "p-delete-memory":(a,id)=>{const p=prefs(a);if(id==="*")p.memoryMeta={};else delete p.memoryMeta[id];syncMemory(a);a.persist();a.back();if(id!=="*")a.back();a.toast("已删除");},
    "p-export":(a)=>{const data=new Blob([JSON.stringify({format:"pangdu-memories",version:1,memories:records(a)},null,2)],{type:"application/json"});const u=URL.createObjectURL(data),el=document.createElement("a");el.href=u;el.download="胖嘟-记忆备份.json";el.click();setTimeout(()=>URL.revokeObjectURL(u),1000);}
  };
  function readFile(a,el){const files=Array.from(el.files||[]),p=prefs(a);if(!files.length)return;
    if(el.dataset.pFile==="avatar"){
      const f=files[0],character=a.state.character;
      if(!["image/png","image/jpeg","image/webp"].includes(f.type)||f.size>4*1024*1024){a.toast("请选择 4 MB 以内的 PNG、JPEG 或 WebP 图片");return;}
      const url=URL.createObjectURL(f),image=new Image();
      image.onload=()=>{try{
        const side=Math.min(image.naturalWidth,image.naturalHeight);
        if(!side)throw Error();
        const canvas=document.createElement("canvas");canvas.width=canvas.height=160;
        canvas.getContext("2d").drawImage(image,(image.naturalWidth-side)/2,(image.naturalHeight-side)/2,side,side,0,0,160,160);
        p.avatars[character]=canvas.toDataURL("image/png");a.chat();a.refresh();
      }catch{a.toast("无法读取此图片，请换一张图片");}finally{URL.revokeObjectURL(url);}};
      image.onerror=()=>{URL.revokeObjectURL(url);a.toast("无法读取此图片，请换一张图片");};image.src=url;
    }
    if(el.dataset.pFile==="backup"){const f=files[0];if(f.size>2000000){a.toast("备份大于 2 MB");return;}f.text().then(raw=>{const d=JSON.parse(raw);if(d.format!=="pangdu-memories"||!Array.isArray(d.memories)||d.memories.length>2000||d.memories.some(m=>!plain(m)||typeof m.text!=="string"||!m.text.trim()||m.text.length>1000))throw Error();const existing=new Set(records(a).map(m=>m.text));let n=0;for(const m of d.memories){const text=m.text.trim();if(existing.has(text))continue;const id=memoryId();p.memoryMeta[id]={id,text,archived:m.archived===true,pinned:m.pinned===true,kind:cats.includes(m.kind)?m.kind:"事实"};existing.add(text);n++;}syncMemory(a);a.refresh();a.toast(`导入 ${n} 条记忆`);}).catch(()=>a.toast("无法读取胖嘟记忆备份"));}
  }
  const themes=Object.keys(palettes);
  function applyPrefs(a){const p=prefs(a),s=a.state,screen=a.$("phone-screen");if(!screen)return;const color=themes.includes(s.color)?palettes[s.color]:s.color==="自定义"&&/^#[0-9a-f]{6}$/i.test(p.customColor)?p.customColor:palettes["梅紫"];document.body.style.setProperty("--plum",color);screen.classList.toggle("p-dark",p.theme==="dark"||(p.theme==="system"&&matchMedia("(prefers-color-scheme: dark)").matches));}
  function floatingActions(a){return `<div class="p-ui">${hasVoiceInput()?a.goRow("语音输入","dictation","mic"):""}${a.row("打字聊天","p-open-chat","","message-square")}${a.goRow("宠物设置","companion","paw-print")}</div>`;}
  routes.dictation=dictation;routes["pet-actions"]=floatingActions;actions["p-open-chat"]=(a)=>{a.close(false);a.$("chat-input")?.focus();};
  function floatSync(a,advance=false){
    const s=a.state,p=prefs(a),el=a.$("p-floating");if(!el)return;
    const show=s.companion&&p.surface==="overlay"&&!document.querySelector(".home-habitat")&&!a.$("chat-app").inert&&!(p.hideTask&&window.pdRich?.busy?.(a.current()?.id));
    el.hidden=!show;if(!show)return;
    if(!el.dataset.dragging){el.style.left=`${Number.isFinite(p.floatX)?p.floatX:84}%`;el.style.top=`${Number.isFinite(p.floatY)?p.floatY:60}%`;}
    el.style.setProperty("--p-float-size",`${Math.round(35+p.petSize*.19)}px`);const paused=quietNow(p)||p.paused;
    el.classList.toggle("p-paused",paused);el.setAttribute("aria-label",`${who[s.character]}，${paused?"继续":"暂停"}活动`);
    if(s.character==="dog"){
      let pet=el.querySelector("pangdu-pet");
      if(!pet){el.innerHTML=dogPlayer(a,p);pet=el.firstElementChild;}
      pet.toggleAttribute("paused",paused||s.reduced);
      syncDog(pet,p);
      if(p.auto)pet.removeAttribute("pose");else if(pet.getAttribute("pose")!==dogPoses[p.pose])pet.setAttribute("pose",dogPoses[p.pose]||"idle");
      el.classList.remove("p-roaming");return;
    }
    if(el.firstElementChild?.localName!=="img")el.innerHTML='<img alt="" draggable="false">';
    if(el.dataset.character!==s.character||el.dataset.pinnedPose!==p.pose||!el.dataset.pose){el.dataset.character=s.character;el.dataset.pinnedPose=p.pose;el.dataset.pose=p.pose;floatingClock=Date.now();floatingCycle=0;}
    if(advance&&!paused&&!el.dataset.dragging&&p.auto&&!s.reduced&&!matchMedia("(prefers-reduced-motion: reduce)").matches&&Date.now()-floatingClock>(floatingCycle%2?p.interval:p.duration)*1000){floatingClock=Date.now();floatingCycle++;el.dataset.pose=floatingCycle%2?"idle":animPoses[(floatingCycle/2)%animPoses.length];}
    const pose=el.dataset.pose,src=artwork(s.character,pose);if(el.firstElementChild.getAttribute("src")!==src)el.firstElementChild.src=src;
    const free=p.auto&&!paused&&pose==="walk";el.classList.toggle("p-roaming",free);el.style.setProperty("--p-speed",`${3.4/p.pace}s`);el.style.setProperty("--p-drift",`${Math.min(14,p.movement*.15)}px`);el.style.setProperty("--p-reach",p.reach/100);
  }
  function addFloat(a){const screen=a.$("phone-screen"),overlay=a.$("screen-overlay");if(!screen||!overlay)return;const el=document.createElement("button");
    el.id="p-floating";el.hidden=true;el.type="button";el.className="p-floating";el.title="单击暂停，双击或长按打开互动，拖动可移动";el.innerHTML='<img alt="" draggable="false">';overlay.before(el);
    let touch=null,pending=0,hold=0,lastTap=0;
    const open=()=>{clearTimeout(pending);lastTap=0;a.go("pet-actions");};
    el.addEventListener("pointerdown",e=>{if(e.button!==0)return;e.preventDefault();el.setPointerCapture(e.pointerId);const b=el.getBoundingClientRect();touch={x:e.clientX,y:e.clientY,dx:b.x+b.width/2-e.clientX,dy:b.y+b.height/2-e.clientY,moved:false,held:false};hold=setTimeout(()=>{if(touch&&!touch.moved){touch.held=true;open();}},550);});
    el.addEventListener("pointermove",e=>{if(!touch)return;const dx=e.clientX-touch.x,dy=e.clientY-touch.y;if(!touch.moved&&Math.hypot(dx,dy)<6)return;touch.moved=true;clearTimeout(hold);el.dataset.dragging="1";const b=screen.getBoundingClientRect(),x=Math.max(10,Math.min(90,100*(e.clientX+touch.dx-b.x)/b.width)),y=Math.max(11,Math.min(80,100*(e.clientY+touch.dy-b.y)/b.height));el.style.left=x+"%";el.style.top=y+"%";Object.assign(prefs(a),{floatX:x,floatY:y});});
    el.addEventListener("pointerup",()=>{clearTimeout(hold);if(!touch)return;if(touch.moved)a.persist();else if(!touch.held){const now=Date.now();if(now-lastTap<310)open();else {lastTap=now;pending=setTimeout(()=>{lastTap=0;actions["p-pause"](a);floatSync(a);},310);}}delete el.dataset.dragging;touch=null;});
    el.addEventListener("pointercancel",()=>{clearTimeout(hold);delete el.dataset.dragging;touch=null;});el.addEventListener("click",e=>{if(e.detail===0)open();});el.addEventListener("contextmenu",e=>{e.preventDefault();open();});
    new MutationObserver(()=>floatSync(a)).observe(a.$("chat-app"),{attributes:true,attributeFilter:["inert"]});
  }
  function edit(a,el,live){const p=prefs(a);
    if(el.hasAttribute("data-p-range")){const k=el.dataset.pRange,val=Number(el.value);if(!Number.isFinite(val)||!Object.hasOwn(defaults,k))return;p[k]=val;el.closest("label").querySelector("output").textContent=`${formatNum(val)}${el.dataset.unit}`;const stage=document.querySelector("[data-p-stage]");if(stage)stage.style.cssText=stageVars(p);if(!live)a.persist();return;}
    if(el.hasAttribute("data-p-search")){const q=el.value.trim().toLocaleLowerCase(),list=document.querySelectorAll("[data-p-memory]");let n=0;list.forEach(row=>{row.hidden=!row.dataset.pMemory.includes(q);if(!row.hidden)n++;});const no=document.querySelector("[data-p-no-memory]");if(no)no.hidden=!!n;return;}
    if(live)return;if(el.hasAttribute("data-p-file")){readFile(a,el);return;}if(!el.hasAttribute("data-p-field"))return;const k=el.dataset.pField,val=el.value.trim();
    if(k==="assistant"){a.state.assistant=val.slice(0,18)||"胖嘟";el.value=a.state.assistant;a.chat();}
    else if(k==="nickname")p.nicknames[a.state.character]=val.slice(0,14);
    else if(k==="customColor"){p.customColor=val;a.state.color="自定义";}
    else if(Object.hasOwn(defaults,k))p[k]=val;
    a.persist();if(["customColor","memoryFilter","voiceLang","theme","introMode"].includes(k))a.refresh();
  }
  function init(a){prefs(a);if(wired)return;wired=true;addFloat(a);
    const overlay=a.$("screen-overlay");
    if(overlay)new MutationObserver(()=>{if(a.stack.at(-1)?.route!=="dictation")resetDictation();}).observe(overlay,{childList:true});
    window.addEventListener("pagehide",resetDictation);
    document.addEventListener("input",e=>{if(e.target instanceof HTMLElement)edit(a,e.target,true);});
    document.addEventListener("change",e=>{if(e.target instanceof HTMLElement)edit(a,e.target,false);});
    matchMedia("(prefers-color-scheme: dark)").addEventListener?.("change",()=>applyPrefs(a));
    function frame(){if(document.hidden){lastPet=null;return;}floatSync(a,true);const stage=document.querySelector("[data-p-stage]");if(!stage){lastPet=null;return;}const p=prefs(a),s=a.state;
      if(s.character==="dog"){syncDog(stage.querySelector("pangdu-pet"),p);return;}
      if(stage!==lastPet){lastPet=stage;petClock=Date.now();cycle=0;return;}
      if(p.paused||!p.auto||quietNow(p)||s.reduced||matchMedia("(prefers-reduced-motion: reduce)").matches)return;
      if(Date.now()-petClock<(cycle%2===0?p.duration:p.interval)*1000)return;petClock=Date.now();cycle++;
      const pose=cycle%2? "idle":animPoses[(cycle/2)%animPoses.length];stage.dataset.pPose=pose;const img=stage.querySelector(".p-actor");img.src=artwork(s.character,pose);img.alt=who[s.character]+poseNames[pose];
    }
    walkTimer=setInterval(frame,400);window.addEventListener("pagehide",()=>{clearInterval(walkTimer);},{once:true});window.addEventListener("pageshow",e=>{if(e.persisted){clearInterval(walkTimer);walkTimer=setInterval(frame,400);}});
  }
  const titles={companion:"宠物角色","pet-actions":"宠物互动","pet-motion":"互动与活动","pet-display":"显示位置","pet-entry":"登场动画","pet-bond":"聊天称呼","pet-studio":"角色头像",intro:"角色登场",appearance:"外观",voice:"语音与朗读","voice-settings":"语音与朗读","voice-sound":"音色与语速",memory:"记忆","p-memory-edit":"编辑记忆","memory-add":"添加记忆","memory-backup":"备份与恢复","p-memory-confirm":"删除记忆"};
  window.pdPersona={quietNow,syncDog,dogPoses,updateStage};
  (window.pdModules||=[]).push({init,applyPrefs,portrait,routes,actions,titles});
})();
