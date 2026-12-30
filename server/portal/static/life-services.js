(() => {
  "use strict";
  const {page, actions, get, value, field, section, external, entry, dateLabel} = window.pdLifeUI;
  const keyField = (a,label="API Key（仅本次使用）") => field(a,"key",label,"","password",'autocomplete="off" spellcheck="false" maxlength="4096"');
  const resultBox = () => '<div class="life-response" id="life-response" role="status" aria-live="polite"></div>';
  class InputError extends Error {}
  const fail = message => { throw new InputError(message); };
  const required = (v,label) => v || fail(`请填写${label}。`);
  const check = (valid) => { if(!valid) fail("服务返回的数据与接口约定不符。"); };
  function checkedEndpoint(text) {
    let u;
    try { u=new URL(text); } catch { fail("请输入完整的服务地址。"); }
    const local=["localhost","127.0.0.1","[::1]"].includes(u.hostname);
    if((u.protocol!=="https:" && !(local&&u.protocol==="http:")) || u.username || u.password || u.search || u.hash)
      fail("请输入 HTTPS 服务地址，本机 localhost 可使用 HTTP。地址中请勿包含账号、参数或片段。");
    return u;
  }
  function resultLink(text) {
    try { const u=new URL(text); return ["https:","http:"].includes(u.protocol)&&!u.username&&!u.password ? u.href : ""; }
    catch { return ""; }
  }
  // The result element belongs to a single panel render. Navigating away discards it.
  async function run(a, action, callback) {
    const box=a.$("life-response");
    if(!box || box.dataset.running==="yes") return;
    box.dataset.running="yes";
    const buttons=[...box.closest(".panel-body").querySelectorAll("button[data-a]")].filter(b=>b.dataset.a===action);
    buttons.forEach(b=>b.disabled=true);
    box.textContent="正在请求…";
    const controller=new AbortController(), timer=setTimeout(()=>controller.abort(),15000);
    async function request(url, options={}) {
      const r=await fetch(url,{...options,signal:controller.signal,credentials:"omit",referrerPolicy:"no-referrer",cache:"no-store",redirect:"error"});
      if(!r.ok) fail(`请求失败（HTTP ${r.status}）。请核对地址、凭据及服务权限。`);
      return r;
    }
    try {
      const html=await callback(request);
      if(box.isConnected) box.innerHTML=html;
    } catch(e) {
      if(box.isConnected) box.textContent=e instanceof InputError ? e.message : controller.signal.aborted ? "请求超时。请检查服务后重试。" : "未取得有效响应。请检查网络、服务地址和服务端跨域设置。";
    } finally {clearTimeout(timer);box.dataset.running="no";buttons.forEach(b=>b.disabled=false);}
  }
  const post = (body,headers={}) => ({method:"POST",headers:{"Content-Type":"application/json",...headers},body:JSON.stringify(body)});
  const bearer = key => ({Authorization:`Bearer ${key}`});
  const affiliates={
    "淘宝联盟":{site:"https://pub.alimama.com/",docs:"https://open.taobao.com/",guide:"在淘宝联盟登录并完成媒体备案，创建推广位取得 mm_ 开头的 PID，再在淘宝开放平台创建应用。",fields:["AppKey","推广位 PID"],secret:"AppSecret"},
    "京东联盟":{site:"https://union.jd.com/",docs:"https://union.jd.com/openplatform",guide:"在京东联盟完成实名与媒体备案，创建推广位，并在开放平台申请应用权限。",fields:["AppKey","联盟 ID（unionId）","推广位 ID（positionId）"],secret:"AppSecret"},
    "多多进宝":{site:"https://jinbao.pinduoduo.com/",docs:"https://open.pinduoduo.com/",guide:"完成推广者认证，创建推广位。在拼多多开放平台申请应用，核对该应用可用的多多进宝权限。",fields:["client_id","推广位 ID（p_id）"],secret:"client_secret"},
    "美团联盟":{site:"https://media.meituan.com/",docs:"https://union.meituan.com/",guide:"在美团联盟完成媒体入驻，按账户展示的申请入口创建应用和推广位，核对媒体编号与权限。",fields:["AppKey","媒体 ID（mediaId）","推广位 ID（positionId）"],secret:"AppSecret"}
  };
  const apis={
    "高德地图":["地理编码","https://lbs.amap.com/api/webservice/guide/api/georegeo"],
    "和风天气":["按经纬度查询实况","https://dev.qweather.com/docs/api/weather/weather-current/"],
    "Brave Search":["搜索网页","https://api-dashboard.search.brave.com/app/documentation/web-search/get-started"],
    "Tavily":["搜索网页","https://docs.tavily.com/documentation/api-reference/endpoint/search"],
    "博查搜索":["搜索网页","https://open.bochaai.com/"]
  };
  page("life-apis","生活与搜索接口",a=>
    a.heading("购物与外卖联盟")+Object.keys(affiliates).map(k=>entry(a,k,"life-api",k,"官方申请、应用和推广位资料",get(a).publicProfiles[k]?"已存资料":"")).join("")+
    a.heading("在线查询")+Object.entries(apis).map(([k,[sub]])=>entry(a,k,"life-api",k,sub)).join(""));
  function affiliate(a,name,f) {
    const profile=get(a).publicProfiles[name] || [];
    return a.heading(name)+a.note(f.guide)+external(a,"官方申请入口",f.site)+external(a,"开放平台与开发资料",f.docs)+
      a.heading("我的申请资料")+f.fields.map((label,i)=>field(a,`profile-${i}`,label,profile[i]||"","text",'maxlength="128" autocomplete="off"')).join("")+
      a.note(`此页只保存应用与推广位编号。${f.secret} 请填入 Android 客户端「设置 → 接口接入」相应平台，以账户实际开通的接口测试。`)+
      a.solid("保存申请资料","life-profile-save",name)+(profile.length?a.row("清除已存资料","life-profile-clear",name,"trash-2"):"")+
      a.goRow("记录商品链接或报价","compare","currency")+external(a,"获取 Android 客户端","download.html");
  }
  actions["life-profile-save"]=(a,name)=>{
    if(!Object.hasOwn(affiliates,name))return;
    const vals=affiliates[name].fields.map((_,i)=>value(a,`profile-${i}`));
    if(!vals.some(Boolean)){a.toast("请至少填写一个应用或推广位编号");return;}
    get(a).publicProfiles[name]=vals;a.refresh();a.toast("已保存申请资料");
  };
  actions["life-profile-clear"]=(a,name)=>{delete get(a).publicProfiles[name];a.refresh();};
  function apiFields(a,name) {
    if(name==="和风天气")return field(a,"host","专属 API Host","","text",'placeholder="从和风控制台复制 xxx.qweatherapi.com" autocomplete="off"')+field(a,"lat","纬度","","number",'min="-90" max="90" step="any"')+field(a,"lon","经度","","number",'min="-180" max="180" step="any"');
    return field(a,"query",name==="高德地图"?"待查询的完整地址":"搜索关键词","","text",'maxlength="300"');
  }
  page("life-api","接口详情",(a,name)=>{
    if(Object.hasOwn(affiliates,name))return affiliate(a,name,affiliates[name]);
    if(!Object.hasOwn(apis,name))return a.goRow("选择服务接口","life-apis","plug");
    return a.heading(name)+external(a,"官方接口文档",apis[name][1])+apiFields(a,name)+keyField(a)+a.solid("查询","life-api-run",name)+resultBox();
  });
  function searchResults(a,name,list) {
    check(Array.isArray(list));
    const links=list.flatMap(i=>{const url=resultLink(i?.url); if(!url)return [];return [external(a,i.title||i.name||new URL(url).hostname,url,String(i.description||i.snippet||i.content||"").slice(0,260))];});
    return a.heading(`${name}查询结果`)+(links.length?links.slice(0,5).join(""):a.note("服务未返回可打开的结果。"));
  }
  const endpoints={
    "Brave Search":async(a,q,k,req)=>{
      const u=new URL("https://api.search.brave.com/res/v1/web/search");u.search=new URLSearchParams({q,count:"3"});
      const data=await (await req(u,{headers:{"X-Subscription-Token":k,Accept:"application/json"}})).json();
      check(data.type==="search" || Array.isArray(data.web?.results));
      return searchResults(a,"Brave",data.web?.results||[]);
    },
    "Tavily":async(a,q,k,req)=>{
      const data=await (await req("https://api.tavily.com/search",post({query:q,max_results:3},bearer(k)))).json();return searchResults(a,"Tavily",data.results);
    },
    "博查搜索":async(a,q,k,req)=>{
      const data=await (await req("https://api.bochaai.com/v1/web-search",post({query:q,count:3},bearer(k)))).json();
      if(data.code!=null&&Number(data.code)!==200)fail("博查未接受本次查询。请核对密钥及账户权限。");
      return searchResults(a,"博查",data.data?.webPages?.value);
    },
    "高德地图":async(a,q,k,req)=>{
      const u=new URL("https://restapi.amap.com/v3/geocode/geo");u.search=new URLSearchParams({address:q,key:k});
      const data=await (await req(u)).json();
      if(data.status!=="1")fail("高德未接受本次查询。请核对 Web 服务 Key、访问限制及配额。");
      check(Array.isArray(data.geocodes));
      return a.heading("高德地址查询结果")+(data.geocodes.length?data.geocodes.slice(0,5).map(x=>{check(typeof x.formatted_address==="string"&&typeof x.location==="string");return section(a,x.formatted_address,`经度,纬度：${x.location}`);}).join(""):a.note("未匹配到地址。"));
    }
  };
  async function weather(a,k,req) {
    const host=value(a,"host").replace(/^https:\/\//i,"").replace(/\/$/,"");
    if(!/^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+qweatherapi\.com$/i.test(host))fail("请复制和风控制台的专属 qweatherapi.com 域名。");
    const lat=Number(required(value(a,"lat"),"纬度")),lon=Number(required(value(a,"lon"),"经度"));
    if(!Number.isFinite(lat)||!Number.isFinite(lon)||Math.abs(lat)>90||Math.abs(lon)>180)fail("纬度必须在 −90 到 90 之间，经度在 −180 到 180 之间。");
    const d=await(await req(`https://${host}/weather/v1/current/${lat}/${lon}`,{headers:{"X-QW-Api-Key":k}})).json();
    check(typeof d.condition?.text==="string" && Number.isFinite(d.temperature?.value) && typeof d.temperature.unit==="string" && Number.isFinite(Date.parse(d.validTime)));
    const attrs=Array.isArray(d.metadata?.attributions)?d.metadata.attributions.filter(s=>typeof s==="string"):[];
    return a.heading("实况天气")+section(a,d.condition.text,`有效时间 ${dateLabel(d.validTime)}`,`${d.temperature.value} ${d.temperature.unit}`)+attrs.map(v=>resultLink(v)?external(a,"天气数据来源",resultLink(v)):a.note(v)).join("");
  }
  actions["life-api-run"]=(a,name)=>run(a,"life-api-run",async req=>{
    const k=required(value(a,"key"),"本次使用的 API Key");
    if(name==="和风天气")return weather(a,k,req);
    check(Object.hasOwn(endpoints,name));return endpoints[name](a,required(value(a,"query"),"查询内容"),k,req);
  });
  page("channels","消息平台",a=>entry(a,"Telegram Bot","channel-detail","Telegram","核对机器人身份或发送一条指定消息","","send")+
    external(a,"飞书开放平台","https://open.feishu.cn/","管理自建应用、机器人与权限")+
    external(a,"微信公众平台","https://mp.weixin.qq.com/","登录并管理自己的公众号"));
  page("channel-detail","Telegram Bot",(a,name)=>{
    if(name!=="Telegram"&&name!=="Telegram Bot")return a.goRow("选择消息平台","channels","plug");
    return external(a,"Telegram Bot API 文档","https://core.telegram.org/bots/api")+
      keyField(a,"Bot Token（仅本次使用）")+a.solid("核对机器人身份","life-telegram","identity")+
      field(a,"chat","目标 chat_id 或频道 @username","","text",'maxlength="128" autocomplete="off"')+
      '<label class="life-field"><span>要发送的消息</span><textarea class="field" rows="3" id="life-message" maxlength="4096"></textarea></label>'+
      a.solid("发送至指定会话","life-telegram","send")+resultBox();
  });
  actions["life-telegram"]=(a,op)=>run(a,"life-telegram",async req=>{
    const token=required(value(a,"key"),"Bot Token");
    if(!/^\d+:[A-Za-z0-9_-]+$/.test(token))fail("Bot Token 格式无效。");
    const send=op==="send",payload={};
    if(send){
      payload.chat_id=required(value(a,"chat"),"目标会话");
      if(!/^(-?\d+|@[A-Za-z0-9_]+)$/.test(payload.chat_id))fail("请输入数字 chat_id 或 @频道用户名。");
      payload.text=required(value(a,"message"),"要发送的消息");
    }
    const d=await(await req(`https://api.telegram.org/bot${token}/${send?"sendMessage":"getMe"}`,post(payload))).json();
    if(d.ok!==true)fail("Telegram 未接受请求。请检查令牌、会话及发言权限。");
    if(send){check(Number.isInteger(d.result?.message_id)&&d.result.chat?.id!=null);return section(a,"Telegram 已接收消息",`会话 ${d.result.chat.id} · 消息编号 ${d.result.message_id}`);}
    check(d.result?.is_bot===true&&Number.isInteger(d.result.id));return section(a,"机器人身份已核对",`${d.result.username?"@"+d.result.username+" · ":""}ID ${d.result.id}`);
  });
  function homeAssistant(a) {
    return field(a,"host","Home Assistant 地址","","url",'placeholder="https://你的 Home Assistant 域名" autocomplete="off"')+
      field(a,"entity","实体 ID","","text",'placeholder="例如 sensor.room_temperature" maxlength="160" autocomplete="off"')+
      keyField(a,"长期访问令牌（仅本次使用）")+a.solid("读取实体状态","life-ha-read")+resultBox()+
      external(a,"Home Assistant REST API 文档","https://developers.home-assistant.io/docs/api/rest/");
  }
  page("remote","智能家居",homeAssistant);page("life-ha","Home Assistant",homeAssistant);
  actions["life-ha-read"]=(a)=>run(a,"life-ha-read",async req=>{
    const u=checkedEndpoint(value(a,"host")),entity=value(a,"entity"),k=required(value(a,"key"),"长期访问令牌");
    if(!/^[a-z][a-z0-9_]*\.[a-z0-9_]+$/.test(entity))fail("请填写完整的实体 ID，例如 sensor.room_temperature。");
    u.pathname=u.pathname.replace(/\/$/,"")+"/api/states/"+entity;
    const d=await(await req(u,{headers:bearer(k)})).json();
    check(d.entity_id===entity&&typeof d.state==="string"&&Number.isFinite(Date.parse(d.last_updated)));
    return section(a,d.attributes?.friendly_name||entity,`${entity} · ${dateLabel(d.last_updated)}`,`${d.state} ${d.attributes?.unit_of_measurement||""}`.trim());
  });
  window.pdLifeNetwork={run,checkedEndpoint,check,fail,post,bearer,keyField,resultBox};
})();
