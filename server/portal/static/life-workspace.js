(() => {
  "use strict";
  const {page,actions,get,value,field,section,entry,uid,dateLabel} = window.pdLifeUI;
  const {run,checkedEndpoint,check,fail,post,bearer,keyField,resultBox} = window.pdLifeNetwork;
  const area=(a,id,label,text="",max=32000)=>`<label class="life-field"><span>${a.esc(label)}</span><textarea class="field" rows="5" maxlength="${max}" id="life-${id}">${a.esc(text)}</textarea></label>`;
  const findServer=(a,id)=>get(a).mcpServers.find(s=>s.id===id);
  page("tools","MCP 工具",a=>a.solid("添加 MCP 服务","life-mcp-new","","plus")+
    (get(a).mcpServers.length?get(a).mcpServers.map(s=>entry(a,s.name,"tool-detail",s.id,s.url)).join(""):a.note("添加自己的 Streamable HTTP 服务地址，即可读取它提供的工具列表。")));
  actions["life-mcp-new"]=a=>a.go("life-mcp-edit","");
  page("life-mcp-edit","MCP 服务",(a,id)=>{
    const s=findServer(a,id)||{};
    return field(a,"name","服务名称",s.name,"text",'maxlength="80"')+field(a,"url","Streamable HTTP 地址",s.url,"url",'maxlength="2048" placeholder="https://你的服务/mcp" autocomplete="off"')+a.solid("保存服务","life-mcp-save",id);
  });
  actions["life-mcp-save"]=(a,id)=>{
    try{
      const name=value(a,"name"),url=checkedEndpoint(value(a,"url")).href,all=get(a).mcpServers;
      if(!name)fail("请填写服务名称。");
      if(all.some(s=>s.url===url&&s.id!==id))fail("此地址已经保存。");
      const previous=findServer(a,id);
      if(previous)Object.assign(previous,{name,url});else all.push({id:uid(),name,url});
      a.persist();a.back();
    }catch(e){a.toast(e.message);}
  };
  page("tool-detail","MCP 服务详情",(a,id)=>{
    const s=findServer(a,id);if(!s)return a.goRow("查看我的服务","tools","blocks");
    return section(a,s.name,s.url)+keyField(a,"Bearer Token（服务需要时填写，仅本次使用）")+
      a.solid("发现工具","life-mcp-list",id)+resultBox()+entry(a,"修改服务","life-mcp-edit",id)+a.row("移除服务","life-mcp-remove",id,"trash-2");
  });
  actions["life-mcp-remove"]=(a,id)=>{get(a).mcpServers=get(a).mcpServers.filter(s=>s.id!==id);a.persist();a.back();};
  const versions=["2025-11-25","2025-06-18","2025-03-26"];
  async function rpcResponse(response,id) {
    const valid=message=>{
      if(message?.jsonrpc!=="2.0" || message.id!==id)return null;
      if(message.error)fail(`服务未完成本次 MCP 请求（${Number.isInteger(message.error.code)?message.error.code:"协议错误"}）。`);
      check(message.result && typeof message.result==="object"); return message.result;
    };
    const type=response.headers.get("content-type")||"";
    if(type.includes("application/json")) {const result=valid(await response.json());check(result);return result;}
    if(!type.includes("text/event-stream") || !response.body)fail("服务未返回 MCP JSON 或事件流。请核对端点。");
    const reader=response.body.getReader(),decoder=new TextDecoder();
    let buffer="",bytes=0;
    try {
      while(true) {
        const chunk=await reader.read();
        if(chunk.value){bytes+=chunk.value.byteLength; if(bytes>2097152)fail("MCP 响应过大。");}
        buffer+=chunk.done?decoder.decode():decoder.decode(chunk.value,{stream:true});
        if(chunk.done)buffer+="\n\n";
        let match;
        while((match=/\r?\n\r?\n/.exec(buffer))) {
          const block=buffer.slice(0,match.index);buffer=buffer.slice(match.index+match[0].length);
          const data=block.split(/\r?\n/).filter(line=>line.startsWith("data:")).map(line=>line.slice(5).replace(/^ /,"")).join("\n");
          if(data){const result=valid(JSON.parse(data));if(result)return result;}
        }
        if(chunk.done)break;
      }
    }finally{reader.cancel().catch(()=>{});}
    fail("事件流结束时没有返回本次请求的结果。");
  }
  actions["life-mcp-list"]=(a,id)=>run(a,"life-mcp-list",async req=>{
    const s=findServer(a,id);if(!s)fail("该服务已移除。");
    const url=checkedEndpoint(s.url),token=value(a,"key");
    const headers={Accept:"application/json, text/event-stream",...(token?bearer(token):{})};
    let seq=0;
    async function rpc(method,params) {
      const id=++seq, response=await req(url,post({jsonrpc:"2.0",id,method,params},headers));
      if(method==="initialize"){
        const session=response.headers.get("Mcp-Session-Id");if(session)headers["Mcp-Session-Id"]=session;
      }
      return rpcResponse(response,id);
    }
    try {
      const init=await rpc("initialize",{protocolVersion:versions[0],capabilities:{},clientInfo:{name:"Pangdu Web",version:"1.0"}});
      if(!versions.includes(init.protocolVersion))fail("该服务协商的 MCP 协议版本暂不支持。");
      check(typeof init.serverInfo?.name==="string" && init.capabilities && typeof init.capabilities==="object");
      headers["MCP-Protocol-Version"]=init.protocolVersion;
      await req(url,post({jsonrpc:"2.0",method:"notifications/initialized"},headers));
      if(!init.capabilities.tools)return section(a,init.serverInfo.name,"此服务未声明工具能力。",init.protocolVersion);
      const tools=[],cursors=new Set();let cursor;
      do {
        const data=await rpc("tools/list",cursor?{cursor}:{});
        check(Array.isArray(data.tools));
        for(const tool of data.tools){
          check(typeof tool?.name==="string" && !!tool.name.trim());
          tools.push(section(a,tool.name,typeof tool.description==="string"?tool.description.slice(0,800):""));
        }
        cursor=data.nextCursor;
        if(cursor!=null){check(typeof cursor==="string" && !cursors.has(cursor));cursors.add(cursor);}
      } while(cursor && cursors.size<20 && tools.length<400);
      return section(a,init.serverInfo.name,`协议 ${init.protocolVersion}`,`${tools.length} 个工具`)+tools.join("")+(cursor?a.note("列表较长，此次展示已读取的前几页。"):"");
    }finally{
      if(headers["Mcp-Session-Id"])req(url,{method:"DELETE",headers}).catch(()=>{});
    }
  });

  function templates(a) {
    return Object.entries(get(a).skills).filter(([,s])=>typeof s?.text==="string");
  }
  const findTemplate=(a,id)=>Object.hasOwn(get(a).skills,id)?get(a).skills[id]:null;
  page("skills","技能模板",a=>a.solid("添加技能模板","life-skill-new","","plus")+
    (templates(a).length?templates(a).map(([id,s])=>entry(a,s.name||id,"skill-detail",id,s.text.slice(0,70))).join(""):a.note("把经常使用的提示词存成模板。在详情页可把内容放入当前对话草稿。")));
  actions["life-skill-new"]=a=>a.go("life-skill-edit","");
  page("life-skill-edit","编辑技能模板",(a,id)=>{
    const s=findTemplate(a,id);
    return field(a,"name","模板名称",s?.name||id||"","text",'maxlength="80"')+area(a,"content","提示词正文",s?.text||"",2000)+
      '<label class="life-field"><span>从 Markdown 或 TXT 填入（最多 2,000 字符）</span><input id="life-skill-file" type="file" accept=".md,.markdown,.txt"></label>'+
      a.row("读取所选文件","life-skill-read","","file-text")+a.solid("保存模板","life-skill-save",id);
  });
  actions["life-skill-read"]=async a=>{
    const file=a.$("life-skill-file")?.files[0],content=a.$("life-content"),name=a.$("life-name");
    if(!file||!/\.(md|markdown|txt)$/i.test(file.name)||file.size>16000){a.toast("请选择含 2,000 字符以内正文的 Markdown 或 TXT 文件");return;}
    try{
      const text=(await file.text()).trim();
      if(!content.isConnected)return;
      if(!text||text.length>2000){a.toast("模板正文需为 1 至 2,000 字符");return;}
      content.value=text;if(!name.value.trim())name.value=file.name.replace(/\.[^.]+$/,"").slice(0,80);
    }catch{if(content.isConnected)a.toast("无法读取文件");}
  };
  actions["life-skill-save"]=(a,id)=>{
    const name=value(a,"name"),text=value(a,"content");if(!name||!text||text.length>2000){a.toast("请填写模板名称和 2,000 字符以内的正文");return;}
    const k=id||uid();get(a).skills[k]={name,text};a.persist();a.back();
  };
  page("skill-detail","技能模板详情",(a,id)=>{
    const s=findTemplate(a,id);if(!s)return a.goRow("查看技能模板","skills","book-open");
    return a.heading(s.name||id)+`<div class="life-template">${a.esc(s.text)}</div>`+a.solid("加入当前聊天草稿","life-skill-use",id)+entry(a,"修改模板","life-skill-edit",id)+a.row("删除模板","life-skill-delete",id,"trash-2");
  });
  actions["life-skill-use"]=(a,id)=>{
    const s=findTemplate(a,id);if(!s)return;
    const text=[a.getDraft().text,s.text].filter(Boolean).join("\n");
    if(text.length>2000){a.toast("加入后草稿超过 2,000 字符，请先缩短草稿或模板");return;}
    a.updateDraft({text});a.persist();a.close();a.composer();a.$("chat-input")?.focus();
  };
  actions["life-skill-delete"]=(a,id)=>{delete get(a).skills[id];delete a.state.skills[id];a.persist();a.back();};

  const tasks=a=>Object.values(get(a).taskList).filter(t=>t.kind==="checklist");
  const task=(a,id)=>Object.hasOwn(get(a).taskList,id)?get(a).taskList[id]:null;
  const progress=t=>`${t.checked.filter(Boolean).length}/${t.steps.length} 项完成`;
  const archives=a=>Array.from(window.pdRich?.taskRefs(a)||[]).filter(r=>Array.isArray(r.t.steps));
  page("tasks","任务清单",a=>a.solid("新建任务清单","life-task-new","","plus")+
    (tasks(a).length?tasks(a).sort((x,y)=>y.at.localeCompare(x.at)).map(t=>entry(a,t.name,"task-detail",t.id,dateLabel(t.at),progress(t))).join(""):a.note("按步骤记录待办，完成后逐项勾选。"))+
    (archives(a).length?a.heading("对话中的历史记录")+archives(a).map(({t})=>entry(a,t.title||t.name||"历史任务","task-detail",t.id,t.status)).join(""):""));
  actions["life-task-new"]=a=>a.go("life-task-edit","");
  page("life-task-edit","新建任务清单",a=>field(a,"name","清单名称","","text",'maxlength="80"')+area(a,"steps","待办事项，每行一项","",3000)+a.solid("创建清单","life-task-save"));
  actions["life-task-save"]=a=>{
    const name=value(a,"name"),steps=value(a,"steps").split(/\r?\n/).map(s=>s.trim()).filter(Boolean);
    if(!name||!steps.length||steps.length>60){a.toast("请填写清单名称和 1 至 60 项待办");return;}
    const id=uid();get(a).taskList[id]={kind:"checklist",id,name,steps,checked:steps.map(()=>false),at:new Date().toISOString()};
    a.persist();a.back();
  };
  page("task-detail","任务详情",(a,id)=>{
    const t=task(a,id);
    if(t?.kind==="checklist")return section(a,t.name,dateLabel(t.at),progress(t))+t.steps.map((s,i)=>a.switchRow(s,"life-task-check",`${id}|${i}`,t.checked[i],t.checked[i]?"已完成":"待办")).join("")+a.row("删除清单","life-task-delete",id,"trash-2");
    const archive=window.pdRich?.byTask(a,id);
    if(archive?.t)return section(a,archive.t.title||archive.t.name||"历史任务",archive.t.status)+archive.t.steps.map((s,i)=>section(a,s,"",i<archive.t.done?"已记录完成":"未记录完成")).join("")+a.row("打开原对话","life-task-chat",archive.c.id);
    return a.goRow("查看我的清单","tasks","list-checks");
  });
  actions["life-task-check"]=(a,val)=>{
    const [id,index]=val.split("|"),t=task(a,id),i=Number(index);
    if(t?.kind==="checklist"&&Number.isInteger(i)&&i>=0&&i<t.steps.length){t.checked[i]=!t.checked[i];a.refresh();}
  };
  actions["life-task-delete"]=(a,id)=>{delete get(a).taskList[id];a.persist();a.back();};
  actions["life-task-chat"]=(a,id)=>{if(a.state.chats.some(c=>c.id===id))a.openChat(id);};
  window.pdLifeTask={control(a,id){if(window.pdRich?.byTask(a,id))a.go("task-detail",id);}};
})();
