(() => {
  "use strict";
  const topics = {
    models: {
      name:"多模型聊天", icon:"messages-square", title:"接入自己的模型，开始第一段对话",
      intro:"准备服务商提供的 API 地址和密钥。每个连接都可保存自己的名称、地址和请求协议。",
      steps:[["为每家服务添加连接","点聊天页右上角头像 → 设置 → 模型与账号。选择厂家后，填写中转站名称、完整 API 地址和密钥，核对协议，再点「保存、获取模型并测试」。测试可能产生费用。"],["在聊天里选厂家和型号","连接通过测试后，回到输入框，先选连接，再选具体型号。可以用文字或加入 TXT、Markdown 资料发出第一条消息。"],["在原对话里切换","收到回复后点输入框旁的厂家或型号，换好后继续发消息。对话和项目归属保持原样。根据新型号的上下文预算，较早消息可能被裁剪。"]],
      scope:"正文和选中的附件内容会发给当前模型服务商。请在 Android 客户端中配置连接。", related:"voice"
    },
    upgrade: {
      name:"Android 安装与更新", icon:"download", title:"在原手机上更新胖嘟",
      intro:"已安装胖嘟时，先保留原应用。相同包名、相同应用签名的更高版本可以覆盖安装，正常升级无需导出再导入。",
      steps:[
        ["检查版本","点聊天页右上角头像 → 设置 → 版本更新 → 检查更新。也能开启「每天自动检查更新」，并允许更新通知。"],
        ["确认后安装","核对新版本和系统要求，再按提示下载。应用会校验安装包，安装由你确认。首次安装可直接在官网下载 APK。"],
        ["提示签名不同怎么办","先停止安装，保留旧版并备份重要对话和附件。请通过意见反馈提供当前版本与提示文字，核实是否有同签名的更新包。"]
      ],
      scope:"网页列出的 SHA-256 用于核对文件是否一致。即使文件完整，应用签名不同也不能覆盖安装。请勿为了更新直接卸载。", related:"migrate"
    },
    migrate: {
      name:"换机与旧版迁移", icon:"folder", title:"换手机前，先把对话备份好",
      intro:"打开聊天页右上角头像 → 设置 → 版本更新 → 备份与迁移对话。请先结束正在运行的任务。",
      steps:[
        ["优先使用加密备份","在原手机选「导出加密备份」，设置 12 至 128 个字符的独立口令。将文件转到新手机，选「导入加密备份」后输入口令。请单独保管口令，遗忘后无法恢复。"],
        ["旧版没有加密备份时","在旧版逐条导出对话，在新手机选「导入旧版对话 · Markdown 明文」，每次一份 UTF-8 文件，不超过 8 MiB。只有分享文字时，选「粘贴旧版分享的对话」，每次最多 10 万字符。"],
        ["核对后导入","预览时核对分段。正文标题被误分成新消息时，点「合并到上一条」。点「确认导入」后已有对话会跳过。给导入的只读对话选好模型再继续。核实记录前请保留旧应用。"]
      ],
      scope:"加密备份包含项目、文字对话、归档和草稿。附件、账本、记忆和设置需另存。账号、模型密钥、系统授权和设备配对需在新设备重新配置。", related:"upgrade"
    },
    usage: {
      name:"用量与费用", icon:"layers-3", title:"看懂本次对话用了多少钱",
      intro:"聊天框旁显示本次对话的 Token 与人民币参考费用。跨模型继续提问时，对话仍归在原项目里。",
      steps:[["查看累计用量","打开聊天页左侧栏 → 用量与费用。按中转站、型号和时间段筛选请求与用量。"],["核对计费依据","展开「价格管理 → 自动价格 / 来源」，核对型号、计价币种和参考汇率。服务商没有返回完整用量时，页面会提示核对。"],["区分参考金额和实扣","模型测试、对话和工具调用都可能产生用量。需要结算时，请以服务商的账单为准。"]],
      scope:"人民币换算采用页面标注日期的参考汇率。参考价与商家折扣、套餐和实际扣费可能不同。", related:"models"
    },
    local: {
      name:"本机文件助手", icon:"folder", title:"在手机上整理一个文件夹",
      intro:"内测版从头像 → 设置 → 本机文件助手进入。无需连接电脑或模型。",
      steps:[["先选择工作范围","通过手机文件选择器选一个本机普通文件夹。暂不支持云盘或整个存储根目录。"],["查看空间和项目结构","点「目录统计」查看文件总量、大小和大文件，或选「梳理项目」查看常见项目标记。单次最多扫描 6 层和 2,500 项。"],["选中后再读正文","「文档摘要」先列文件，点选后摘录标题与原文要点。支持不超过 128 KiB 的 UTF-8 文档，格式包括 Markdown、TXT 和 RST。"]],
      scope:"处理过程在本机完成，可随时停止。文件助手只读，不执行命令。", related:"computer"
    },
    tools: {
      name:"MCP 工具与技能", icon:"plug", title:"把常用能力放进对话",
      intro:"从聊天页左侧栏分别进入「MCP 工具」和「技能」，可以按任务选择需要的能力。",
      steps:[["连接工具","进入 MCP 工具，核对服务地址、认证要求和可用工具后再启用。"],["管理技能","进入技能页，先读清技能说明、所需工具与授权范围，再启用要使用的技能。"],["核实结果","在对话中说清目标。任务需要确认时检查目标、可能的外部操作和数据范围，再决定是否继续。"]],
      scope:"只接入可信的服务。工具可能把请求参数发往外部，技能也会影响模型的执行步骤。", related:"channels"
    },
    phone: {
      name:"手机控制", icon:"smartphone", title:"决定胖嘟可以操作哪些手机应用",
      intro:"在 Android 版使用手机控制。能否在后台完成某个动作，取决于目标应用提供的接口和你授予的系统权限。",
      steps:[["选择允许操作的应用","点聊天页右上角头像 → 设置 → 权限与手机控制 → 可控应用，找到需要操作的应用，按要办的事情设置读取或操作范围。"],["按任务开启权限","应用支持后台接口时优先走接口。需要识别界面或代按控件时，根据手机上的提示进入系统设置，开启相应的无障碍服务。"],["检查这一次操作","如果操作需要切到别的应用，先看清请求的应用和动作，再决定是否交出屏幕。任务结束后，可以在系统设置或胖嘟里撤回相关授权。"]],
      scope:"网页提供权限说明。Android 的系统授权由机主在手机上完成，部分应用和受保护界面会限制自动操作。",source:["Android 无障碍服务说明","https://developer.android.com/guide/topics/ui/accessibility/service?hl=zh-cn"],related:"computer"
    },
    computer: {
      name:"连接 Windows 电脑", icon:"terminal", title:"从手机直连自己的电脑",
      intro:"Android 内测版需要能在局域网内访问电脑。两台设备可用同一 Wi-Fi 或热点，电脑也可以接网线。请先确认 Windows 已启用 OpenSSH Server 并允许你的账户登录。",
      steps:[
        ["选择连接方式","只用 SSH 终端可直接手动添加。要扫码、共享桌面或托管会话，请将可信版本的 pangdu-link.exe 放在 Windows 用户主目录（%USERPROFILE%）并运行。"],
        ["在手机上添加","进入左侧栏 → 我的电脑。点「手动添加」填写地址、端口和用户名，或用「扫码添加」扫描助手显示的连接码。请核对后再保存。"],
        ["核对身份再登录","选「SSH 终端」，核对手机与电脑上的 SSH 公开指纹。若不一致，请停止连接。核对后用本次密码或已获电脑授权的手机密钥登录。"]
      ],
      scope:"扫码只保存连接信息，不会登录或授予桌面控制权。连接码含地址和用户名，请勿公开。官网不转发连接。", related:"desktop"
    },
    desktop: {
      name:"共享电脑桌面", icon:"smartphone", title:"先在电脑上允许查看，再决定能否操作",
      intro:"完成电脑连接设置后，使用内测版 Windows 连接助手即可共享一块显示器。胖嘟内置桌面通过 SSH 直连，无需安装 PangduStream。",
      steps:[
        ["在电脑上选屏幕","先关闭私人窗口与通知。点「共享桌面」，选好显示器再点「等待手机」。两分钟内没有连接时请重新开启。"],
        ["在手机上连接","打开「我的电脑」，选择电脑 → SSH 终端 → 连接电脑桌面。核对两端的六位码，一致后在 60 秒内到电脑点「允许查看」。"],
        ["需要操作时另行授权","默认只读。在电脑点「允许控制」并「确认本次」后，手机才可点按、滚动和输入短文字。点「撤销控制」返回只读，点「结束共享」断开。"]
      ],
      scope:"退出手机共享页、电脑锁屏、变更显示配置或断开后，需要重新授权。画面不会自动交给模型。请勿在共享时输入密码或执行支付。", related:"sessions"
    },
    sessions: {
      name:"终端与会话状态", icon:"activity", title:"手机断开后，哪些任务还会继续？",
      intro:"普通 SSH 终端断开后，助手无法恢复该窗口。要在手机断开后继续工作，先在电脑端启动本机终端或托管智能体，保持电脑唤醒和助手运行。",
      steps:[
        ["只查看终端输出","电脑点「本机终端 → 启动本机终端」。手机点「查看电脑托管的终端」，核对六位码后在电脑点「允许本次」。默认只分享随后产生的文字，手机不能输入。"],
        ["继续智能体任务","电脑点「智能体会话」，选择已授权的 ACP 程序和工作目录，点「允许并启动」。手机使用同一账户，在「AI 智能体」里选同一程序和目录，开启「电脑托管」。"],
        ["用语音写任务","智能体连接就绪后，点输入框旁的麦克风。首次授权后再点一次开始听写，文字只会追加到草稿。核对后点「发送」。普通终端和只读预览没有此入口。"],
        ["看进度或停止","电脑点「回到托管会话」查看任务或待确认事项。「会话动态」记录本次运行中两类会话各最近 40 条状态变化。只想稍后继续就点手机的「断开」。要结束任务，在电脑点「停止托管」并确认。"]
      ],
      scope:"本机终端预览需 Windows 10 1809 及以上或 Windows 11。退出助手会结束托管，重启电脑无法恢复。工作目录不限制智能体访问其他文件。", related:"pc-task"
    },
    "pc-task": {
      name:"从聊天发起电脑任务", icon:"messages-square", title:"由你确认发给电脑的每个任务",
      intro:"Android 内测版可在手机本地聊天里提出电脑任务。先在「我的电脑」核对电脑身份，确认智能体已经安装并授权。",
      steps:[
        ["提出任务","告诉胖嘟要在哪台电脑、哪个文件夹、用哪个智能体做什么。出现待确认请求时，任务尚未发送。"],
        ["在手机确认","五分钟内进入「我的电脑」，找到「来自聊天」的任务，点「连接后确认」。核对电脑、程序、目录与任务全文，选择「仅本次发送」或「拒绝任务」。"],
        ["决定是否分享回复","默认在电脑会话查看结果。如需让原聊天查询本次回复，发送前勾选相应选项。最多分享 4,000 字。"]
      ],
      scope:"此入口限本机聊天。不要在任务里写密码、私钥或令牌。智能体提出额外操作时，按每次请求的内容决定是否允许。", related:"computer"
    },
    projects: {
      name:"项目与任务", icon:"folder", title:"让同一件事的对话留在一起",
      intro:"打开聊天页左侧栏，按最近使用时间找会话，或从项目中选择一段对话。",
      steps:[["建立项目","选择「项目」，创建项目并按要做的事命名。可以在项目里开启新对话。"],["带上相关资料","用输入框旁的加号添加附件，在发送前核对内容。适用格式和上限以手机提示为准。"],["跟进任务","在左侧栏选择「任务」查看执行情况。对话需要保留但暂时不用时，可移至归档。"]],
      scope:"项目方便整理资料和对话。发送消息前请核对当前模型以及将要提交的附件。", related:"local"
    },
    pet: {
      name:"胖嘟的角色", icon:"paw-print", title:"让胖嘟按自己的节奏活动",
      intro:"在手机界面里使用胖嘟狗形象，给角色取名字，决定平时怎样出现。",
      steps:[["设置角色","点聊天页右上角头像查看胖嘟狗形象。要改称呼，请进入「设置 → 称呼、音色与主题色」。"],["调节活动","打开「桌面宠物」，调整大小、速度和间隔，按自己的习惯暂停或恢复。"],["调整外观、记忆与音色","在角色侧栏可以分别打开「记忆」和「外观」。想调整声音，进入「设置 → 语音与唤醒」，选择设备提供的音色。"]],
      scope:"跨应用悬浮属于 Android 系统能力，需要在手机上单独授权。",related:"voice"
    },
    shopping: {
      name:"同款比价", icon:"layers-3", title:"比较两份报价的到手价",
      intro:"在胖嘟左侧栏选择「生活 → 商品比价」，核对草稿后补充商品信息。也可以直接用下方计算器比价。",
      steps:[["确认同款","核对型号、规格、件数和收货地区，选择两家平台。"],["填入结算明细","记录商品小计、运费和附加费，以及已生效的优惠。包邮或无优惠时填 0，尚未确认的金额请先到结算页核对。"],["比较差价","点「计算到手价」查看两份合计与差价。实际付款前再次核对到期时间和优惠适用范围。"]],
      scope:"页面计算器仅在浏览器内计算。把商品信息作为聊天消息发送时，所选模型服务将收到这些信息。", related:"commerce"
    },
    commerce: {
      name:"生活服务接口", icon:"plug", title:"查看当前能用的生活服务",
      intro:"从左侧栏进入「生活 → 生活服务接口」，也可以在设置里找到同名入口。",
      steps:[["先看服务能力","核对手机页面列出的平台、支持的查询和所需授权。"],["按平台配置","如需开发者资料，请在对应平台取得授权后配置。登记资料不保证能获取实时商品价、余票或库存。"],["回到原平台确认","价格、配送、库存随时间和地区变化。下单和支付请在原平台核对并亲自完成。"]],
      scope:"服务商分别管理账号和可用数据。只配置当前查询需要的凭据。", related:"shopping"
    },
    channels: {
      name:"消息平台连接", icon:"message-square", title:"把消息发到指定会话",
      intro:"在 Android 版从飞书或微信的已绑定单聊与胖嘟交流。",
      steps:[["飞书 · 手机连接","在飞书开放平台为应用开启机器人与消息权限，用长连接订阅 im.message.receive_v1 并发布。进入胖嘟的飞书连接，在机器人单聊发送页面给出的绑定码。"],["微信 · 手机连接","在胖嘟的微信连接中获取二维码，扫码绑定自己的账号并开启消息接收。用绑定账号发文字，回复会回到原单聊。可单独决定是否允许发起手机后台任务。"]],
      scope:"令牌可代表机器人操作。保存在自己的设备上，并在原平台撤销已停用或意外泄露的令牌。",related:"commerce"
    },
    life: {
      name:"取件与记账", icon:"inbox", title:"查取件码，汇总本月支出",
      intro:"在左侧栏选择「生活」。点击快捷操作后会先填写聊天草稿，由你确认后发送。",
      steps:[["先核对授权","在「生活数据授权」和「设置 → 权限与手机控制」里检查可使用的数据来源。只开放任务需要的权限。"],["查看待取快递","选择「待取快递」，确认草稿后发送。识别结果取决于手机已收到的通知和已授权的短信记录。"],["查看本月支出","选「本月账本」，根据需要改写统计时间或分类。识别记录可能遗漏，请与原始账单核对。"]],
      scope:"取件码可以用来领取包裹。请勿向不相关的人分享通知、验证码或账单。", related:"phone"
    },
    travel: {
      name:"地图与天气", icon:"list-checks", title:"查路线、车次和城市天气",
      intro:"在 Android 内测版左侧栏进入「生活」，选择「地图与出行」或「城市天气」。点击查询后将打开对应服务。",
      steps:[
        ["找地点和路线","输入目的地后可在高德地图搜索。再填出发地、选择出行方式，就能用百度地图应用或网页版查看路线。"],
        ["查车次和余票","点「铁路 12306 · 查车次和余票」，在 12306 页面填写车站和日期。余票与购票条件以该页面为准。"],
        ["看天气预报","输入城市名称后查看预报。没有直达链接时，点「中国天气网 · 选择城市」，再选城市或区县。"]
      ],
      scope:"这两个入口不读取手机定位。地图服务会收到本次查询的地点，外部服务按各自的隐私设置处理信息。",related:"commerce"
    },
    voice: {
      name:"语音交流", icon:"audio-lines", title:"用语音继续聊天",
      intro:"在 Android 版里，可以把说的话放进聊天草稿。对方的回复是否读出来，由你决定。",
      steps:[["打开听写","点聊天框的麦克风，按提示授予录音权限。"],["核对后发送","识别结果进入草稿，检查人名、数字和地名，再点发送。"],["选择朗读","在语音设置里选设备提供的音色。聊天框的扬声器按键控制自动朗读，关闭后仍然可以看文字。"]],
      scope:"只在方便录音的环境开启麦克风。转写文本随对话发给当前模型，具体识别方式以客户端设置为准。",related:"models"
    },
    home: {
      name:"家电与遥控器", icon:"air-vent", title:"给空调、电视配一个遥控器",
      intro:"有红外发射器的 Android 手机可以直接对着家电发指令。如果家里已有 Home Assistant，也可以使用网络连接。",
      steps:[["Android · 试按实体设备","从左侧栏进入「生活 → 智能家居」，选「添加遥控器 · 按键匹配」，选设备和品牌，对准家电试开关或温度。只有家电真的响应，才保存这一组按键。"],["Android · 交给胖嘟","给设备起名并开启允许胖嘟控制。可以自己按遥控器，也可以让胖嘟把已配好的空调调到 24 度。温度、风速和模式取决于匹配的码表。"],["读取设备状态","在家电连接填写自己 Home Assistant 的实例地址、访问令牌和设备实体 ID，请求读取状态。手机需要能访问该实例。"]],
      scope:"红外通常只能发送信号，手机无法从一次发射确认家电是否收到。Home Assistant 可以对支持状态回报的设备重新查询。",source:["Home Assistant 接口说明","https://contributors.home-assistant.io/core/internals/rest-api/"],related:"life"
    }
  };
  const el=id=>document.getElementById(id),icon=(name,size=17)=>window.pdIcon(name,size);
  document.querySelectorAll("[data-i]").forEach(i=>{i.innerHTML=icon(i.dataset.i); i.setAttribute("aria-hidden","true");});
  for(const [id,t] of Object.entries(topics)) {
    const link=document.createElement("a"); link.href=`#${id}`; link.className="lesson-switch"; link.dataset.topic=id; link.innerHTML=`${icon(t.icon)}<span>${t.name}</span>`; el("topics").append(link);
    el("topic-picker").add(new Option(t.name,id));
  }
  el("topic-picker").addEventListener("change",event=>{location.hash=event.target.value;});
  function render(focus=false) {
    const hash=location.hash.slice(1), id=Object.hasOwn(topics,hash)?hash:"models", topic=topics[id];
    el("topic-picker").value=id;
    document.querySelectorAll("[data-topic]").forEach(a=>{if(a.dataset.topic===id) a.setAttribute("aria-current","true"); else a.removeAttribute("aria-current");});
    el("lesson-title").textContent=topic.title; el("lesson-intro").textContent=topic.intro; el("steps").replaceChildren();
    for(const [heading,body] of topic.steps){ const li=document.createElement("li"),h=document.createElement("h3"),p=document.createElement("p"); h.textContent=heading; p.textContent=body; li.append(h,p);el("steps").append(li); }
    el("scope-label").textContent="数据与授权"; el("scope").textContent=topic.scope;
    if (topic.source) {
      const reference = document.createElement("a");
      reference.href = topic.source[1];
      reference.textContent = topic.source[0];
      reference.className = "guide-reference";
      el("scope").append(" ",reference);
    }
    const usesComputer=["computer","desktop","sessions","pc-task"].includes(id);
    el("try-link").href=usesComputer?"download.html#windows":"download.html";
    el("try-link").innerHTML=`${usesComputer?"查看 Windows 助手":"下载 Android 版"} ${icon("arrow-up-right")}`;
    el("related-link").href=`#${topic.related}`; el("related-link").innerHTML=`${topics[topic.related].name} ${icon("arrow-right")}`;
    el("calculator").hidden=id!=="shopping"; document.title=`${topic.name} · 胖嘟使用指南`;
    if(focus){el("lesson-title").focus({preventScroll:true}); el("guide-main").scrollIntoView({block:"start"});}
  }
  const platforms=["淘宝 / 天猫","京东","拼多多","抖音","美团","饿了么","苏宁","唯品会"];
  const fields=[["total","商品小计"],["shipping","运费与附加费"],["coupon","已生效优惠"]];
  for(let i=0;i<2;i++) {
    const set=document.createElement("fieldset"); const num=i+1;
    set.innerHTML=`<legend>报价${num===1?"一":"二"}</legend><label>平台<select name="platform${num}">${platforms.map((p,j)=>`<option${i===j?" selected":""}>${p}</option>`).join("")}</select></label>`;
    for(const [key,label] of fields){ const parent=document.createElement("label"),input=document.createElement("input"); parent.textContent=`${label}（元）`; input.name=key+num; input.type="number"; input.inputMode="decimal"; input.required=true; input.min="0";input.max="99999999";input.step="0.01"; parent.append(input); set.append(parent); }
    el("quote-fields").append(set);
  }
  const form=el("price-form"), result=el("calc-result");
  form.addEventListener("input",()=>{result.textContent="";});
  form.addEventListener("submit",e=>{
    e.preventDefault(); const data=new FormData(form),money=n=>`¥${(n/100).toFixed(2)}`;
    if(data.get("platform1")===data.get("platform2")){result.textContent="请选两家不同的平台。";return;}
    const quotes=[1,2].map(n=>{
      const cents=k=>Math.round(Number(data.get(k+n))*100), final=cents("total")+cents("shipping")-cents("coupon");
      return {name:`报价${n===1?"一":"二"}（${data.get("platform"+n)}）`,final};
    });
    if(quotes.some(q=>q.final<0)){ result.textContent="优惠超过商品金额和运费之和，请核对结算明细。"; return; }
    const [a,b]=quotes, diff=a.final-b.final;
    const summary=diff===0?"两份报价的到手价相同。":`${diff<0?a.name:b.name} 便宜 ${money(Math.abs(diff))}。`;
    result.textContent=`${a.name} ${money(a.final)}\n${b.name} ${money(b.final)}\n${summary}`;
  });
  window.addEventListener("hashchange",()=>render(true)); render();
})();
