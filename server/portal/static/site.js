(() => {
  "use strict";
  const el = id => document.getElementById(id);
  const onlinePage = window.isSecureContext && ["http:", "https:"].includes(location.protocol);
  const api = "api/v1/feedback";
  const receiptsKey = "pangdu.feedback.receipts.v1", draftKey = "pangdu.feedback.draft.v1";
  const labels = {received:"已收到", planned:"已计划", in_progress:"跟进中", done:"已完成", declined:"已谢绝"};
  const status = el("feedback-status"), form = el("feedback-form"), msg = el("message");
  const read = (key, fallback) => { try { return JSON.parse(localStorage.getItem(key)) ?? fallback; } catch { return fallback; } };
  const save = (key, value) => { try { localStorage.setItem(key, JSON.stringify(value)); return true; } catch { return false; } };
  function uuid() {
    if (crypto.randomUUID) return crypto.randomUUID();
    const bytes = crypto.getRandomValues(new Uint8Array(16)); bytes[6] = (bytes[6] & 15) | 64; bytes[8] = (bytes[8] & 63) | 128;
    const hex = Array.from(bytes, b => b.toString(16).padStart(2,"0")).join("");
    return [hex.slice(0,8),hex.slice(8,12),hex.slice(12,16),hex.slice(16,20),hex.slice(20)].join("-");
  }
  function validReceipt(item) {
    return item && /^PD-\d{8}-[A-F0-9]{16}$/.test(item.id) && typeof item.lookupToken === "string" && /^[\w-]{43}$/.test(item.lookupToken) && item.submitted !== false;
  }
  let draft = read(draftKey, {}), requestId = draft?.clientRequestId || uuid();
  const cached = read(receiptsKey, []);
  let receipts = Array.isArray(cached) ? cached.filter(validReceipt) : [];
  const rememberKey="pangdu.feedback.remember.v1";
  const remember=el("remember-receipt");
  remember.checked = read(rememberKey, false) === true;
  const previousReceiptIds = new Set(receipts.map(item => item.id));
  function saveReceipts() {
    const records = remember.checked ? receipts.slice(0, 1) : receipts.filter(item => previousReceiptIds.has(item.id));
    return save(receiptsKey, records);
  }
  remember.addEventListener("change", () => {
    previousReceiptIds.clear();
    save(rememberKey, remember.checked);
    saveReceipts();
  });
  if (draft?.message) { msg.value = draft.message; el("contact").value = draft.contact || ""; el("kind").value = draft.kind || "bug"; }
  function saveDraft() { return save(draftKey,{message:msg.value,contact:el("contact").value,kind:el("kind").value,clientRequestId:requestId}); }
  function count() { el("feedback-count").textContent = `${msg.value.length} / ${msg.maxLength}`; }
  count();
  form.addEventListener("input", () => { requestId=uuid(); msg.setCustomValidity(""); saveDraft(); count(); });
  document.querySelectorAll("[data-i]").forEach(i => { i.innerHTML=window.pdIcon(i.dataset.i,20); i.setAttribute("aria-hidden","true"); });
  const heroPet = el("hero-pet");
  const togglePet = el("toggle-pet");
  if (heroPet && togglePet && window.customElements) {
    const motionPreference = window.matchMedia("(prefers-reduced-motion: reduce)");
    function updatePetButton() {
      togglePet.hidden = motionPreference.matches;
      togglePet.textContent = heroPet.hasAttribute("paused") ? "继续活动" : "暂停动作";
    }
    customElements.whenDefined("pangdu-pet").then(() => {
      updatePetButton();
      motionPreference.addEventListener("change", updatePetButton);
      togglePet.addEventListener("click", () => {
        heroPet.toggleAttribute("paused");
        updatePetButton();
      });
    });
  }
  document.querySelectorAll("[data-close]").forEach(button => button.onclick=()=>button.closest("dialog").close());
  document.querySelectorAll("[data-dialog]").forEach(button => button.onclick=()=>{
    const dialog=el(button.dataset.dialog); dialog.showModal();
    setMode("write");
  });
  async function request(url, options={}) {
    if(!onlinePage) throw new Error("当前为本地文件，无法连接反馈服务。");
    let response,data;
    try { response=await fetch(url,{...options,cache:"no-store",redirect:"error",credentials:"omit",signal:AbortSignal.timeout(10000)}); data=await response.json(); }
    catch { throw new Error("反馈服务暂时无法连接。"); }
    if(!response.ok) throw new Error(data?.error?.message || "服务暂时无法处理此请求。");
    return data;
  }
  function storeReceipt(item) {
    receipts=[item,...receipts.filter(r=>r.id!==item.id)];
    const saved=saveReceipts(); renderHistory(); return saved && remember.checked;
  }
  function element(tag, text, cls) { const node=document.createElement(tag); node.textContent=text; if(cls) node.className=cls; return node; }
  function renderHistory() {
    const list=el("history-list"); list.replaceChildren(); el("empty-history").hidden=receipts.length>0;
    for(const item of receipts) {
      const row=document.createElement("li"), actions=element("div","","receipt-actions");
      const checked=item.updatedAt||item.createdAt, date=checked && new Date(checked);
      row.append(element("small",`上次记录 · ${labels[item.status] || "待查询"}${date && Number.isFinite(+date) ? ` · ${date.toLocaleString("zh-CN")}` : ""}`),element("p",item.message||item.id));
      if(item.reply) row.append(element("p",item.reply,"reply-text"));
      actions.append(element("small",`单号 ${item.id}`));
      const detail=element("details",""), summary=element("summary","查看查询凭证","receipt-toggle");
      detail.append(summary,element("code",item.lookupToken,"receipt-token"));
      const refresh=element("button","更新进度","plain-link"), withdraw=element("button","撤回反馈","plain-link");
      refresh.type=withdraw.type="button"; refresh.onclick=()=>lookup(item.id,item.lookupToken);
      withdraw.onclick=async()=>{
        if(!window.confirm(`撤回反馈 ${item.id}？撤回后将无法查询。`)) return;
        withdraw.disabled=true;
        try {
          const data=await request(`${api}/${item.id}`,{method:"DELETE",headers:{Authorization:`Bearer ${item.lookupToken}`}});
          if(data?.deleted!==true) throw new Error("服务未确认撤回，请稍后查询进度。");
          receipts=receipts.filter(r=>r.id!==item.id); saveReceipts(); renderHistory(); status.textContent="反馈已撤回。";
        } catch(e){ status.textContent=e.message; } finally { withdraw.disabled=false; }
      };
      actions.append(refresh,withdraw); row.append(actions,detail); list.append(row);
    }
  }
  function setMode(mode) {
    status.textContent=""; form.hidden=mode!=="write"; el("history-view").hidden=mode!=="history";
    document.querySelectorAll("[data-mode]").forEach(b=>b.setAttribute("aria-pressed",String(b.dataset.mode===mode)));
    if(mode==="history") renderHistory();
  }
  document.querySelectorAll("[data-mode]").forEach(b=>b.onclick=()=>setMode(b.dataset.mode));
  form.addEventListener("submit",async e=>{
    e.preventDefault(); const content=msg.value.trim();
    if(content.length<10){ msg.setCustomValidity("请至少填写 10 个字。"); msg.reportValidity(); return; }
    const payload={kind:el("kind").value, message:content, contact:el("contact").value.trim(), platform:"web",appVersion:"web",osVersion:"",clientRequestId:requestId};
    const inputs=Array.from(form.elements); inputs.forEach(x=>x.disabled=true); status.textContent="正在提交…";
    try {
      const data=await request(api,{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify(payload)});
      if(!validReceipt(data)) throw new Error("服务未返回有效回执。");
      const saved=storeReceipt({...data,message:content,kind:payload.kind}); form.reset(); requestId=uuid(); saveDraft(); count(); setMode("history");
      status.textContent=saved?"反馈已提交。单号和查询凭证已保存在这台设备。":"反馈已提交。请复制单号和查询凭证，关闭本页后可凭回执查询。";
    } catch(err){ const saved=saveDraft(); status.textContent=`${err.message}${saved?"草稿已保存在本机，可稍后重试。":"请保留本页文字，稍后重试。"}`; }
    finally { inputs.forEach(x=>x.disabled=false); }
  });
  async function lookup(id,token) {
    try {
      const data=await request(`${api}/${encodeURIComponent(id)}`,{headers:{Authorization:`Bearer ${token}`}});
      if(data?.id!==id || !Object.hasOwn(labels,data.status) || !validReceipt({id,lookupToken:token})) throw new Error("服务未返回有效的进度记录。");
      const existing=receipts.find(r=>r.id===id); storeReceipt({...existing,...data,lookupToken:token}); status.textContent=`已更新进度 · ${labels[data.status]}`;
    } catch(err){ status.textContent=err.message; }
  }
  el("lookup-form").addEventListener("submit",e=>{e.preventDefault(); lookup(el("lookup-id").value.trim(),el("lookup-token").value.trim());});
  function openFromHash() {
    const key=location.hash==="#lookup"?"history":location.hash.slice(1);
    if(key==="download") { location.replace("download.html"); return; }
    if(!["feedback","history"].includes(key)) return;
    const dialog=el(key==="history"?"feedback":key);
    document.querySelectorAll("dialog[open]").forEach(other=>{if(other!==dialog) other.close();});
    if(!dialog.open) dialog.showModal();
    setMode(key==="history"?"history":"write");
  }
  window.addEventListener("hashchange",openFromHash); openFromHash();
})();

