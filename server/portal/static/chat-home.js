(() => {
  "use strict";
  const names = { dog: "胖嘟狗" };

  const role = a => a.state.companion && a.state.personal.surface === "overlay" ? a.state.character : "orbit";

  function render(a) {
    const selected = role(a);
    const art = selected === "orbit" ? `
      <div class="orbit-art" aria-hidden="true">
        <i></i><i></i><img src="assets/pangdu-prism.svg" alt="" width="180" height="180" draggable="false">
      </div>` : companionArt(a,selected);
    return `<section class="chat-welcome" data-role="${selected}" aria-labelledby="welcome-title">
      <div class="welcome-center">
        ${art}
        <div class="home-greeting">
          <h2 id="welcome-title">你好，我是<span>${a.esc(a.state.assistant)}</span></h2>
          <p></p>
        </div>
        <button type="button" class="home-model" ${a.action("go","connections")}>${a.ico("layers",18)}<span>连接模型</span>${a.ico("arrow-right",17)}</button>
      </div>
      <div class="home-actions">
        <button type="button" ${a.action("go","attachment")}><i>${a.ico("file-text",19)}</i>读文件</button>
        <button type="button" ${a.action("go","devices")}><i>${a.ico("smartphone",19)}</i>手机控制</button>
        <button type="button" ${a.action("go","remote")}><i>${a.ico("air-vent",19)}</i>智能家居</button>
      </div>
    </section>`;
  }

  function companionArt(a,role) {
    return `      <div class="home-habitat" data-role="${role}">
        <button type="button" class="home-pet-options" ${a.action("go","companion")} aria-label="宠物角色与活动设置">${a.ico("paw-print",14)} ${names[role]}</button>
        <div class="home-pet-ground" aria-hidden="true"></div>
        <button type="button" class="home-pet-spot" aria-label="和${names[role]}互动" ${a.action("home-pet-greet")}>
          ${role==="dog"?'<pangdu-pet role="img" aria-label="胖嘟狗"><img class="pet-cover" src="assets/pangdu-pup.webp" alt="" draggable="false"></pangdu-pet>':`<span class="home-pet-body"><img src="assets/persona-${role}-idle.webp" alt="" draggable="false"></span>`}
        </button>
        <button type="button" class="home-pet-motion" ${a.action("home-pet-motion")} aria-label="暂停活动"></button>
      </div>`;
  }

  function sync(a) {
    const welcome = a.$("chat-feed")?.querySelector(".chat-welcome");
    if (!welcome) { pauseTimer(); active = null; return; }
    const connected = window.pdModels.hasConnection(a);
    const model = welcome.querySelector(".home-model");
    model.dataset.v = connected ? "model-library" : "connections";
    model.querySelector("span").textContent = connected ? "切换模型" : "连接模型";
    welcome.querySelector(".home-greeting p").textContent = connected ?
      "今天想一起做点什么？" : "连接自己的模型，在同一段对话里随时切换";
    const habitat = welcome.querySelector(".home-habitat");
    if (!habitat) { pauseTimer(); active = null; return; }
    const quiet = window.pdPersona.quietNow(a.state.personal);
    const paused = quiet || a.state.personal.paused;
    const reduced = a.state.reduced || matchMedia("(prefers-reduced-motion: reduce)").matches;
    const toggle = habitat.querySelector(".home-pet-motion");
    const motionLocked = reduced || quiet;
    const label = motionLocked ? (quiet ? "安静时段" : "已减少动态") :
      paused || !a.state.personal.auto ? "继续活动" : "暂停活动";
    if (toggle.title !== label) {
      toggle.title = label;
      toggle.setAttribute("aria-label",label);
      toggle.innerHTML = a.ico(motionLocked ? "sliders-horizontal" : paused || !a.state.personal.auto ? "play" : "pause",14);
    }
    habitat.dataset.still = String(paused || reduced || !a.state.personal.auto);
    habitat.style.setProperty("--pet-scale", String(Math.min(1.22,Math.max(.7,a.state.personal.petSize/200))));
    if(roleIsDog(habitat)) {
      pauseTimer();
      const player=habitat.querySelector("pangdu-pet");
      player.toggleAttribute("paused",paused||reduced||a.$("chat-app").inert);
      if(!a.state.personal.auto){
        const pose=window.pdPersona.dogPoses[a.state.personal.pose]||"idle";
        if(player.getAttribute("pose")!==pose)player.setAttribute("pose",pose);
      }else player.removeAttribute("pose");
      window.pdPersona.syncDog(player,a.state.personal);
    } else pauseOrStart(a, habitat);
  }

  const motions = [
    { pose:"look", action:"observe", beats:.66 },
    { pose:"walk", action:"walk", beats:.78 },
    { pose:"peek", action:"sniff", beats:.5 },
    { pose:"wave", action:"jump", beats:.28 },
    { pose:"sit", action:"sit", beats:.5 },
    { pose:"sleep", action:"sleep", beats:1.1 },
    { pose:"idle", action:"wake", beats:.45 }
  ];
  let active, timer = 0, index = 0, direction = 1;
  const roleIsDog = node => node.dataset.role === "dog";
  const pauseTimer = () => { clearTimeout(timer); timer = 0; };
  const canMove = (a, node) => node?.isConnected && node.dataset.still === "false" &&
    !document.hidden && !a.$("chat-app").inert;

  function paint(node, motion, still = false) {
    const actor = node.querySelector(".home-pet-body img");
    const role = node.dataset.role;
    const src = still ? `assets/rig-base-${role}.webp` :
      `assets/persona-${role}-${motion.pose}.webp`;
    if (actor.getAttribute("src") !== src) actor.src = src;
    node.dataset.motion = motion.action;
  }

  function advance(a) {
    pauseTimer();
    if (!canMove(a, active)) return;
    const motion = motions[index];
    const p = a.state.personal;
    const duration = 1000 * Math.max(.65, (motion.pose === "sleep" ? p.interval : p.duration) * motion.beats / p.pace);
    active.style.setProperty("--move-time",`${Math.round(duration)}ms`);
    if (motion.action === "walk") {
      const width = active.clientWidth;
      const reach = Math.max(0,(width - active.querySelector(".home-pet-spot").offsetWidth)/2 - 15);
      active.style.setProperty("--pet-x",`${Math.round(direction * reach * p.movement / 100)}px`);
      direction *= -1;
    }
    paint(active,motion);
    index = (index+1)%motions.length;
    timer = setTimeout(()=>advance(a),duration);
  }

  function pauseOrStart(a, node) {
    if (active !== node) { pauseTimer(); active = node; index = 0; direction = 1; }
    if (!canMove(a,node)) {
      pauseTimer();
      if (node.dataset.still === "true") paint(node,{action:"still",pose:"idle"},true);
    } else if (!timer) advance(a);
  }

  function init(a) {
    const watch = () => {
      const node = document.querySelector(".home-habitat");
      if (node) sync(a);
      else { pauseTimer(); active = null; }
    };
    const observer = new MutationObserver(watch);
    observer.observe(a.$("chat-app"),{attributes:true,attributeFilter:["inert"]});
    document.addEventListener("visibilitychange",watch);
    matchMedia("(prefers-reduced-motion: reduce)").addEventListener("change",watch);
    window.addEventListener("pagehide",pauseTimer);
    window.addEventListener("pageshow",watch);
  }

  function greet(a) {
    const player=document.querySelector(".home-habitat pangdu-pet");
    if(player){
      if(player.hasAttribute("paused")) { a.go("pet-actions"); return; }
      player.playOnce("jump");
      return;
    }
    if (!active?.isConnected) return;
    if (!canMove(a,active)) { a.go("pet-actions"); return; }
    index = 3; advance(a);
  }

  const routes = {
    devices: a => `<div class="device-group">${a.heading("这部手机")}
      ${a.goRow("手机控制权限","permissions","smartphone","管理系统权限和可以操作的应用")}
      ${a.goRow("后台执行","sys-env","layers","查看 Android 执行环境")}
      ${a.heading("电脑")}
      ${a.goRow("电脑终端","computer","terminal","从手机查看输出和发送指令","规划中")}</div>`,
    computer: a => `<div class="device-feature">${a.ico("terminal",28)}<h3>从手机打开电脑终端</h3>
      <p>此功能正在规划。电脑端完成配对和授权后，计划支持在手机里发送指令、查看输出和停止任务。</p>
      <a href="help.html#computer">了解电脑连接${a.ico("arrow-up-right",15)}</a></div>`
  };
  function toggleMotion(a){
    const p=a.state.personal;
    if(window.pdPersona.quietNow(p)){a.go("pet-motion");return;}
    if(a.state.reduced||matchMedia("(prefers-reduced-motion: reduce)").matches){a.go("appearance");return;}
    if(!p.auto){p.auto=true;p.paused=false;}else p.paused=!p.paused;
    a.refresh();
  }
  window.pdChatHome = { render, role };
  (window.pdModules ||= []).push({ init, sync, routes, titles:{devices:"我的设备",computer:"电脑终端"}, actions:{"home-pet-greet":greet,"home-pet-motion":toggleMotion} });
})();
