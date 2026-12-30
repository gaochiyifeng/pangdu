(() => {
  "use strict";
  const routes = {}, actions = {}, titles = {};
  const page = (id, title, render) => { titles[id] = title; routes[id] = render; };
  const get = a => a.state.life;
  const uid = () => globalThis.crypto?.randomUUID?.() || `${Date.now()}-${Math.random().toString(36).slice(2)}`;
  const value = (a, id) => a.$(`life-${id}`)?.value.trim() || "";
  function field(a, id, label, initial = "", type = "text", options = "") {
    return `<label class="life-field"><span>${a.esc(label)}</span><input id="life-${id}" class="field" type="${type}" value="${a.esc(initial)}" ${options}></label>`;
  }
  function select(a, id, label, values, selected) {
    return `<label class="life-field"><span>${a.esc(label)}</span><select id="life-${id}" class="field">${values.map(x => `<option${x === selected ? " selected" : ""}>${a.esc(x)}</option>`).join("")}</select></label>`;
  }
  const section = (a, title, detail, end = "") => `<div class="life-rec"><div><strong>${a.esc(title)}</strong><small>${a.esc(detail)}</small></div><b>${a.esc(end)}</b></div>`;
  const entry = (a, label, route, id, detail = "", tail = "", icon = "") => a.row(label, "life-open", `${route}|${id}`, icon, detail, tail);
  const external = (a, label, url, detail = "") => `<a class="choice" href="${a.esc(url)}" target="_blank" rel="noopener noreferrer">${a.ico("arrow-up-right", 17)}<span class="grow">${a.esc(label)}${detail ? `<small>${a.esc(detail)}</small>` : ""}</span></a>`;
  const money = cents => `¥${(cents / 100).toFixed(2)}`;
  function cents(text) {
    if (text === "") return null;
    if (!/^\d{1,8}(?:\.\d{1,2})?$/.test(text)) throw Error("金额需为非负数，最多两位小数。");
    const [whole, part = ""] = text.split(".");
    return Number(whole) * 100 + Number(part.padEnd(2, "0"));
  }
  const amountField = (a,id,label,n) => field(a,id,label,n == null ? "" : (n/100).toFixed(2),"number",'min="0" max="99999999.99" step="0.01" inputmode="decimal"');
  const timeString = (instant = Date.now()) => { const d = new Date(instant); return new Date(d.getTime()-d.getTimezoneOffset()*60000).toISOString().slice(0,16); };
  const dateLabel = iso => new Date(iso).toLocaleString("zh-CN", {year:"numeric",month:"2-digit",day:"2-digit",hour:"2-digit",minute:"2-digit",hour12:false});
  function safeLink(s) {
    const found = s.match(/https?:\/\/[^\s<>"'，。！？【】]+/i);
    if (!found) return "";
    try { const u = new URL(found[0]); if (u.username || u.password || !u.hostname.includes(".")) return ""; return u.href; } catch { return ""; }
  }
  const platforms = {
    "淘宝":["taobao.com","tmall.com","tb.cn","tmall.hk"], "京东":["jd.com","jd.hk","3.cn","jd.cn"], "拼多多":["pinduoduo.com","yangkeduo.com"], "美团":["meituan.com","meituan.net","dianping.com"], "饿了么":["ele.me"], "抖音":["douyin.com","jinritemai.com"], "苏宁":["suning.com"], "唯品会":["vip.com"]
  };
  function identifyPlatform(link) {
    if(!link) return "";
    const host=new URL(link).hostname.toLowerCase();
    return Object.keys(platforms).find(name=>platforms[name].some(suffix=>host===suffix||host.endsWith(`.${suffix}`))) || "";
  }
  const normalize = s => String(s || "").normalize("NFKC").toLowerCase().trim().replace(/\s+/g," ");
  const expired = q => q.coupon > 0 && q.expires && Date.parse(q.expires) <= Date.now();
  const belowThreshold = q => q.coupon > 0 && q.threshold != null && q.base != null && q.base < q.threshold;
  function total(q) {
    if (expired(q) || ![q.base,q.ship,q.coupon].every(Number.isSafeInteger)) return null;
    return q.base + q.ship - (belowThreshold(q) ? 0 : q.coupon);
  }
  const formatQuote = q => expired(q) ? "优惠已过期" : total(q) == null ? "待补费用" : money(total(q));
  let expiryTimer;
  function refreshWhenCouponExpires(a, quotes) {
    clearTimeout(expiryTimer);
    const now=Date.now(),panel=a.stack.at(-1);
    const times=quotes.filter(q=>q.coupon>0).map(q=>Date.parse(q.expires)).filter(t=>t>now);
    if(!times.length)return;
    const next=times.reduce((earliest,t)=>Math.min(earliest,t),Infinity);
    expiryTimer=setTimeout(()=>{if(a.stack.at(-1)===panel)a.refresh();},Math.min(next-now+20,2147483647));
  }
  function summary(a) {
    const groups = new Map();
    for (const q of [...get(a).quotes].sort((x,y)=>Date.parse(y.time)-Date.parse(x.time)||y.savedAt-x.savedAt)) {
      if (!q.product || !q.spec || !q.platform) continue;
      const key=JSON.stringify([normalize(q.product),normalize(q.spec),q.quantity]);
      if (!groups.has(key)) groups.set(key,new Map());
      const byPlatform=groups.get(key), platform=normalize(q.platform);
      if (!byPlatform.has(platform)) byPlatform.set(platform,q);
    }
    const summaries=[];
    for (const byPlatform of groups.values()) {
      const eligible=[...byPlatform.values()].filter(q=>total(q)!=null).sort((x,y)=>total(x)-total(y));
      if (eligible.length<2) continue;
      const [first,second]=eligible, gap=total(second)-total(first);
      summaries.push(`<article class="life-comparison"><header><strong>${a.esc(first.product)}</strong><small>${a.esc(first.spec)} · ${first.quantity} 件</small></header><p>${gap ? `${a.esc(first.platform)}比${a.esc(second.platform)}少付 <b>${money(gap)}</b>` : `${a.esc(first.platform)}与${a.esc(second.platform)}到手价相同`}</p>${eligible.map(q=>entry(a,q.platform,"life-quote",q.id,dateLabel(q.time),formatQuote(q))).join("")}</article>`);
    }
    return summaries.join("");
  }
  function compare(a) {
    const rows=get(a).quotes, report=summary(a);
    refreshWhenCouponExpires(a,rows);
    return a.solid("添加商品报价","life-quote-new","","plus") + (report ? a.heading("同款到手价")+report+a.note("同商品、规格和件数按平台取最新一笔；价差比较最低的两家。结算前请核对运费、优惠条件与报价时间。") : a.note(rows.length ? "至少两家不同平台的商品名称、规格和件数一致，并补齐标价、运费与优惠后，可计算价差。" : "粘贴商品链接，或手动记录结算页报价。两家平台有同款报价后即可比较。")) + (rows.length?a.heading("我的报价")+rows.slice().sort((x,y)=>Date.parse(y.time)-Date.parse(x.time)).map(q=>entry(a,q.product||q.platform||"已存链接","life-quote",q.id,`${q.platform||"平台待填"} · ${q.spec||"规格待填"} · ${dateLabel(q.time)}`,formatQuote(q))).join(""):"");
  }
  page("compare","跨平台比价",compare);
  actions["life-quote-new"]=(a)=>a.go("life-quote-edit","");
  page("life-quote-edit","记录报价",(a,id)=>{
    const q=get(a).quotes.find(x=>x.id===id)||{};
    return field(a,"link","商品链接或平台分享文字",q.link,"text",'maxlength="3000" autocomplete="off"')+field(a,"platform","平台名称（常见链接自动识别）",q.platform,"text",'maxlength="40"')+
      field(a,"product","商品名称与型号",q.product,"text",'maxlength="100"')+field(a,"spec","规格、容量或套装",q.spec,"text",'maxlength="100"')+field(a,"quantity","购买件数",q.quantity??1,"number",'min="1" max="99999" step="1"')+
      amountField(a,"base","商品小计（元，全部件数合计）",q.base)+amountField(a,"ship","运费与附加费（包邮填 0）",q.ship)+amountField(a,"coupon","优惠金额（无优惠填 0）",q.coupon)+amountField(a,"threshold","满多少元可用（选填，按商品小计）",q.threshold)+field(a,"expires","优惠截止时间（选填）",q.expires?timeString(q.expires):"","datetime-local")+field(a,"terms","其他优惠条件或店铺备注",q.terms,"text",'maxlength="160"')+
      field(a,"time","看到报价的时间",q.time?timeString(q.time):timeString(),"datetime-local")+a.note("费用未知可留空。到手价 = 商品小计 + 运费与附加费 − 实际优惠。未达到门槛时不扣优惠。已过期的含券报价不参与排名。")+a.solid("保存报价","life-quote-save",id,"check")+a.row("取消","back","","x");
  });
  actions["life-quote-save"]=(a,id)=>{
    try {
      const raw=value(a,"link"),link=safeLink(raw), typed=value(a,"platform"), detected=identifyPlatform(link), platform=detected||typed;
      if(raw&&!link) throw Error("请粘贴含有效 HTTP 或 HTTPS 链接的分享文字。");
      if(typed && detected && normalize(typed)!==normalize(detected)) throw Error(`此链接属于${detected}，请核对平台名称。`);
      const product=value(a,"product"),spec=value(a,"spec"),quantity=Number(value(a,"quantity"));
      if(!link&&(!platform||!product)) throw Error("请粘贴商品链接，或填写平台和商品名称。");
      if(!Number.isInteger(quantity)||quantity<1||quantity>99999) throw Error("购买件数需为 1 到 99999 的整数。");
      const base=cents(value(a,"base")),ship=cents(value(a,"ship")),coupon=cents(value(a,"coupon")),t=Date.parse(value(a,"time"));
      const threshold=cents(value(a,"threshold")), endText=value(a,"expires"), end=Date.parse(endText);
      if(endText&&!Number.isFinite(end)) throw Error("请填写有效的优惠截止时间。");
      if(base!=null&&ship!=null&&coupon!=null&&(threshold==null||base>=threshold)&&coupon>base+ship) throw Error("优惠金额超过商品小计与运费的合计。");
      if(!Number.isFinite(t)||t>Date.now()+60000) throw Error("请填写有效的历史或当前报价时间。");
      const row={id:id||uid(),link,platform,product,spec,quantity,base,ship,coupon,threshold,expires:endText?new Date(end).toISOString():"",terms:value(a,"terms"),time:new Date(t).toISOString(),savedAt:Date.now()};
      const rows=get(a).quotes, idx=rows.findIndex(q=>q.id===id);
      if(id&&idx<0) throw Error("这笔报价已删除。");
      if(idx<0) rows.push(row); else rows[idx]=row;
      a.persist();a.back();a.toast("报价已保存到此浏览器");
    }catch(e){a.toast(e.message);}
  };
  page("life-quote","报价明细",(a,id)=>{
    const q=get(a).quotes.find(x=>x.id===id);if(!q)return a.note("报价已删除。");
    refreshWhenCouponExpires(a,[q]);
    const cost=n=>n==null?"待补":money(n);
    return a.heading(q.product||"商品名称待填")+section(a,q.platform||"平台待填",`${q.spec||"规格待填"} · ${q.quantity} 件`,formatQuote(q))+section(a,"商品小计 / 运费 / 优惠",[q.base,q.ship,q.coupon].map(cost).join(" / "))+(q.threshold!=null?section(a,"优惠门槛",`商品小计满 ${money(q.threshold)} 可用`,belowThreshold(q)?"未达门槛，未扣优惠":""):"")+(q.expires?section(a,"优惠截止",dateLabel(q.expires),expired(q)?"已过期，不参与排名":""):"")+section(a,"报价时间",dateLabel(q.time))+(q.terms?section(a,"优惠条件或备注",q.terms):"")+(q.link?external(a,"打开原商品链接",q.link,new URL(q.link).hostname):"")+entry(a,"修改报价","life-quote-edit",q.id)+a.row("删除报价","life-quote-delete",q.id,"trash-2");
  });
  actions["life-quote-delete"]=(a,id)=>{get(a).quotes=get(a).quotes.filter(q=>q.id!==id);a.persist();a.back();};
  const sceneGroups={
    "购物与外卖":[["跨平台比价","compare","比较同款结算价","currency"],["外卖","food","核对配送与优惠","list-filter"]],
    "居家日常":[["快递取件码","parcel","登记和核销取件码","inbox"],["随手记账","expense","记录收支与分类","notebook-pen"],["生活缴费","utility","登记自查账单","list-checks"],["智能家居","remote","查看 Home Assistant 实体状态","air-vent"]],
    "出门旅行":[["地图与天气","commute","地点查询、实况天气","pin"],["火车票与机票","ticket","查看官方班次与票价","calendar-days"],["酒店","hotel","查看房型与入住条件","pin"],["电影","movie","查看影院排片","calendar-days"]]
  };
  const destinations={food:[["美团外卖","https://waimai.meituan.com/"],["饿了么","https://www.ele.me/"]],ticket:[["铁路 12306","https://www.12306.cn/"],["中国国航","https://www.airchina.com.cn/"]],hotel:[["携程酒店","https://hotels.ctrip.com/"]],movie:[["猫眼电影","https://www.maoyan.com/"]]};
  let category="全部", ledgerPeriod="本月";
  page("scenes","生活",a=>`<nav class="life-nav" aria-label="生活分类">${["全部",...Object.keys(sceneGroups)].map(g=>`<button type="button" ${a.action("life-category",g)} aria-pressed="${category===g}">${a.esc(g)}</button>`).join("")}</nav>`+
    Object.entries(sceneGroups).filter(([g])=>category==="全部"||category===g).map(([g,rows])=>a.heading(g)+rows.map(([n,id,sub,icon])=>["compare","remote"].includes(id)?a.goRow(n,id,icon,sub):entry(a,n,"life-scene",id,sub,"",icon)).join("")).join("")+a.heading("数据与接口")+a.goRow("生活数据授权","life-privacy","shield-check")+a.goRow("生活与搜索接口","life-apis","plug"));
  actions["life-category"]=(a,v)=>{category=v;a.refresh();};
  actions["life-open"]=(a,v)=>{const cut=v.indexOf("|");if(cut!==-1)a.go(v.slice(0,cut),v.slice(cut+1));};
  const localForms={
    parcel:{title:"快递取件码",collection:"parcels",labels:["快递平台或承运方","取件码","取件点（选填）"],button:"登记取件码"},
    utility:{title:"生活账单",collection:"bills",labels:["收费单位或账单类型","应付金额（元）","备注或到期日（选填）"],button:"登记已查账单"}
  };
  function localForm(a,id) {
    const f=localForms[id],rows=get(a)[f.collection];
    return a.heading(f.title)+field(a,"source",f.labels[0],"","text",'maxlength="80"')+(id==="utility"?amountField(a,"record",f.labels[1],null):field(a,"record",f.labels[1],"","text",'maxlength="64"'))+field(a,"where",f.labels[2],"","text",'maxlength="120"')+a.solid(f.button,"life-record",id)+
      a.heading("本机记录")+(rows.length?rows.slice().reverse().map(x=>a.row(`${x.source} · ${id==="utility"?money(x.amount):x.code}`,"life-remove-record",`${id}|${x.id}`,"",[x.note,dateLabel(x.at)].filter(Boolean).join(" · "),id==="utility"?"移除":"已取移除","x")).join(""):a.note("暂无手动登记的记录。"));
  }
  const filteredLedger=a=>get(a).ledger.filter(x=>{const now=new Date(),d=new Date(x.at);if(ledgerPeriod==="全部")return true;return now.getFullYear()===d.getFullYear()&&now.getMonth()===d.getMonth()&&(ledgerPeriod!=="今天"||now.getDate()===d.getDate());});
  function ledger(a){const rows=filteredLedger(a), sum=k=>rows.filter(x=>x.kind===k).reduce((n,x)=>n+Math.round(x.amount*100),0);return a.heading("随手记账")+select(a,"kind","收支类型",["支出","收入"])+amountField(a,"amount","金额（元）",null)+select(a,"expense-cat","类别",["餐饮","交通","购物","工资","其他"])+field(a,"query","备注","","text",'maxlength="100"')+a.solid("记一笔","life-expense")+a.tabs(["今天","本月","全部"],ledgerPeriod,"life-ledger-range")+section(a,ledgerPeriod,`收入 ${money(sum("收入"))} · 支出 ${money(sum("支出"))}`)+rows.slice().reverse().map(x=>a.row(`${x.title||x.cat} · ${money(Math.round(x.amount*100))}`,"life-expense-remove",x.id,"",`${x.kind} · ${x.cat} · ${dateLabel(x.at)}`,"删除","x")).join("");}
  page("life-scene","生活工具",(a,id)=>{
    if(id==="shopping"||id==="compare")return compare(a);
    if(id==="expense")return ledger(a);
    if(localForms[id])return localForm(a,id);
    if(id==="commute")return entry(a,"高德地址查询","life-api","高德地图")+entry(a,"和风实况天气","life-api","和风天气")+external(a,"打开高德地图","https://www.amap.com/");
    const dest=destinations[id];if(!dest)return a.goRow("查看生活工具","scenes","layout-grid");
    return dest.map(([n,url])=>external(a,n,url,"在平台查看实时信息")).join("")+(id==="food"?a.goRow("记录外卖报价","compare","currency","把相同餐品、份量、包装配送费用及可用券记入比价单"):"");
  });
  actions["life-record"]=(a,id)=>{const f=localForms[id];if(!f)return;try{const source=value(a,"source"),s=value(a,"record");if(!source||!s)throw Error("请填好前两项。");const row={id:uid(),source,note:value(a,"where"),at:new Date().toISOString()};if(id==="utility")row.amount=cents(s);else row.code=s;get(a)[f.collection].push(row);a.refresh();}catch(e){a.toast(e.message);}};
  actions["life-remove-record"]=(a,v)=>{const [id,key]=v.split("|"),k=localForms[id]?.collection;if(k){get(a)[k]=get(a)[k].filter(x=>x.id!==key);a.refresh();}};
  actions["life-expense"]=(a)=>{try{const amount=cents(value(a,"amount"));if(!amount)throw Error("请输入大于零的金额。");get(a).ledger.push({id:uid(),kind:value(a,"kind"),cat:value(a,"expense-cat"),title:value(a,"query"),amount:amount/100,at:new Date().toISOString()});a.refresh();}catch(e){a.toast(e.message);}};
  actions["life-expense-remove"]=(a,id)=>{get(a).ledger=get(a).ledger.filter(x=>x.id!==id);a.refresh();};
  actions["life-ledger-range"]=(a,v)=>{ledgerPeriod=v;a.refresh();};
  const scopes={quotes:["商品报价",q=>`${q.product||"待填名称"} / ${q.spec||"待填规格"} / ${q.platform||"待填平台"} / ${formatQuote(q)} / ${dateLabel(q.time)}`],parcels:["快递取件码",q=>[q.source,q.code,q.note].filter(Boolean).join(" / ")],ledger:["收支账本",q=>`${q.kind} ${money(Math.round(q.amount*100))} / ${q.cat} / ${q.title||""}`],bills:["生活账单",q=>`${q.source} / ${money(q.amount)} / ${q.note}`]};
  page("life-privacy","生活数据授权",a=>a.note("按资料类别控制从本机记录摘录到聊天草稿的权限。发送前可在输入框修改。")+Object.entries(scopes).map(([id,[n]])=>entry(a,n,"life-grant",id,`${get(a)[id].length} 条本机记录`,get(a).grants[id]?.enabled?"允许摘录":"未允许","shield-check")).join(""));
  page("life-grant","资料使用范围",(a,id)=>{if(!scopes[id])return a.note("没有该资料分类。");const p=get(a).grants[id]||{}, rows=get(a)[id];return a.heading(scopes[id][0])+a.switchRow("允许摘录到聊天草稿","life-consent",id,!!p.enabled,"仅限此类别的手动记录，可随时关闭")+field(a,"frequency","每小时最多摘录次数",p.limit||3,"number",'min="1" max="6" step="1"')+a.solid("保存频率","life-freq",id)+(p.enabled&&rows.length?a.heading("选择一条摘录")+rows.slice().reverse().map(x=>a.row(scopes[id][1](x),"life-excerpt",`${id}|${x.id}`,"clipboard")).join(""):"")+(p.log?.length?section(a,"最近一次摘录",dateLabel(p.log.at(-1))):"");});
  const pref=(a,id)=>get(a).grants[id]||={enabled:false,limit:3,log:[]};
  actions["life-consent"]=(a,id)=>{if(scopes[id]){const p=pref(a,id);p.enabled=!p.enabled;a.refresh();}};
  actions["life-freq"]=(a,id)=>{const n=Number(value(a,"frequency"));if(!scopes[id]||!Number.isInteger(n)||n<1||n>6){a.toast("请输入 1 到 6 的整数");return;}pref(a,id).limit=n;a.refresh();};
  actions["life-excerpt"]=(a,v)=>{const [id,key]=v.split("|"),p=scopes[id]&&pref(a,id),record=p&&get(a)[id].find(r=>r.id===key);if(!p?.enabled||!record){a.toast("未获授权或记录已移除");return;}const now=Date.now();p.log=p.log.filter(t=>now-t<3600000);if(p.log.length>=p.limit){a.toast("已达到本小时摘录次数");return;}const old=a.getDraft().text||"",text=[old,scopes[id][1](record)].filter(Boolean).join("\n");if(text.length>2000){a.toast("当前草稿空间不足");return;}p.log.push(now);a.updateDraft({text});a.persist();a.close();a.composer();a.$("chat-input")?.focus();};
  function init(a){
    const prev=a.state.life||{};
    if(prev.lifeVersion!==2){
      const ledger=Array.isArray(prev.ledger)?prev.ledger.filter(x=>x.id&&Number.isFinite(x.amount)&&x.amount>0&&Number.isFinite(Date.parse(x.at))):[];
      const skills={};for(const [name,s] of Object.entries(prev.skills||{})){
        if(typeof s?.text!=="string" || !s.text.trim() || (name==="出门检查"&&s.text==="检查钥匙、雨伞和今日行程。"))continue;
        skills[uid()]={name,text:s.text};
      }
      a.state.life={lifeVersion:2,ledger,quotes:[],bills:[],parcels:[],grants:{},publicProfiles:{},mcpServers:[],skills,taskList:{},devices:[],taskLimit:3};
      a.state.tools={};a.state.channels={};a.state.skills=Object.fromEntries(Object.keys(skills).map(n=>[n,false]));
    }
  }
  window.pdLifeUI={page,actions,get,value,field,section,select,external,entry,uid,dateLabel,safeLink};
  (window.pdModules||=[]).push({init,routes,actions,titles});
})();
