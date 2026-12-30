/* Vendor templates and dated reference rates mirror the Android assets. */
(() => {
  "use strict";
  const VENDORS = [["anthropic","Claude",2,"https://api.anthropic.com/v1"],["openai","OpenAI",1,"https://api.openai.com/v1"],["gemini","Gemini",3,"https://generativelanguage.googleapis.com/v1beta"],["openrouter","OpenRouter",0,"https://openrouter.ai/api/v1"],["deepseek","DeepSeek",0,"https://api.deepseek.com/v1"],["siliconflow","硅基流动 SiliconFlow",0,"https://api.siliconflow.cn/v1"],["qwen","通义千问 Qwen",0,"https://dashscope.aliyuncs.com/compatible-mode/v1"],["doubao","豆包 Doubao",0,"https://ark.cn-beijing.volces.com/api/v3"],["kimi","Kimi (月之暗面)",0,"https://api.moonshot.cn/v1"],["zhipu","智谱 GLM",0,"https://open.bigmodel.cn/api/paas/v4"],["minimax","MiniMax",0,"https://api.minimax.chat/v1"],["grok","Grok (xAI)",0,"https://api.x.ai/v1"],["stepfun","阶跃星辰 StepFun",0,"https://api.stepfun.com/v1"],["yi","零一万物 Yi",0,"https://api.lingyiwanwu.com/v1"],["baichuan","百川智能 Baichuan",0,"https://api.baichuan-ai.com/v1"],["hunyuan","腾讯混元",0,"https://api.hunyuan.cloud.tencent.com/v1"],["spark","讯飞星火",0,"https://spark-api-open.xf-yun.com/v1"],["groq","Groq",0,"https://api.groq.com/openai/v1"],["together","Together AI",0,"https://api.together.xyz/v1"],["fireworks","Fireworks AI",0,"https://api.fireworks.ai/inference/v1"],["mistral","Mistral AI",0,"https://api.mistral.ai/v1"],["perplexity","Perplexity",0,"https://api.perplexity.ai"],["antigravity","Antigravity",0,""],["typesafe","TypeSafe / Jev",0,""],["opencode","OpenCode",0,""],["commandcode","Command Code",0,""],["cline","Cline",0,""],["custom","其他兼容平台",0,""]];
  const PRICES = {
    "claude-fable-5":[10,50,1,12.5,1000000],
    "claude-fable-5-1":[10,50,0.25,12.5,1000000],
    "claude-haiku-4-5":[1,5,0.1,1.25,200000],
    "claude-haiku-4-5-20251001":[1,5,0.1,1.25,200000],
    "claude-haiku-5-5":[0.1,0.5,0.01,0.125,1000000],
    "claude-mythos-5":[10,50,1,12.5,1000000],
    "claude-mythos-5-1":[10,50,0.25,12.5,1000000],
    "claude-mythos-preview":[10,50,1,12.5,1000000],
    "claude-opus-4-5":[5,25,0.5,6.25,200000],
    "claude-opus-4-5-20251101":[5,25,0.5,6.25,200000],
    "claude-opus-4-6":[5,25,0.5,6.25,1000000],
    "claude-opus-4-6-20260205":[5,25,0.5,6.25,1000000],
    "claude-opus-4-6-thinking":[5,25,0.5,6.25,1000000],
    "claude-opus-4-7":[5,25,0.5,6.25,1000000],
    "claude-opus-4-7-20260416":[5,25,0.5,6.25,1000000],
    "claude-opus-4-8":[5,25,0.5,6.25,1000000],
    "claude-opus-5":[5,25,0.5,6.25,1000000],
    "claude-opus-5-5":[4,20,0.2,5,1000000],
    "claude-sonnet-4-5":[3,15,0.3,3.75,200000],
    "claude-sonnet-4-5-20250929":[3,15,0.3,3.75,200000],
    "claude-sonnet-4-5-20250929-v1:0":[3,15,0.3,3.75,200000],
    "claude-sonnet-4-6":[3,15,0.3,3.75,1000000],
    "claude-sonnet-5":[2,10,0.2,2.5,1000000],
    "claude-sonnet-5-5":[2,10,0.1,2.5,1000000],
    "codex-auto-review":[0.2,1.2,0.02,0.25,922000],
    "deepseek-chat":[0.28,0.42,0.028,null,131072],
    "deepseek-flash":[0.3,1.2,0.006,0,1000000],
    "deepseek-reasoner":[0.28,0.42,0.028,null,131072],
    "deepseek-v3-2-251201":[0,0,null,null,98304],
    "deepseek-v4-flash":[0.3,1.2,0.006,0,1000000],
    "deepseek-v4-flash-vision-exp":[0.3,1.2,0.006,0,1000000],
    "deepseek-v4-pro":[1.32,3.96,0.044,0,1000000],
    "gemini-2.0-flash-exp-image-generation":[0,0,null,null,32768],
    "gemini-2.5-computer-use-preview-10-2025":[1.25,10,null,null,128000],
    "gemini-2.5-flash":[0.3,2.5,0.03,null,1048576],
    "gemini-2.5-flash-image":[0.3,2.5,null,null,32768],
    "gemini-2.5-flash-lite":[0.1,0.4,0.01,null,1048576],
    "gemini-2.5-flash-lite-preview-09-2025":[0.1,0.4,0.01,null,1048576],
    "gemini-2.5-flash-native-audio-latest":[0.5,2,null,null,131072],
    "gemini-2.5-flash-native-audio-preview-09-2025":[0.5,2,null,null,1048576],
    "gemini-2.5-flash-native-audio-preview-12-2025":[0.5,2,null,null,131072],
    "gemini-2.5-flash-preview-09-2025":[0.3,2.5,0.03,null,1048576],
    "gemini-2.5-flash-preview-tts":[0.5,10,null,null,8192],
    "gemini-2.5-pro":[1.25,10,0.125,1.25,1048576],
    "gemini-2.5-pro-preview-tts":[1,20,0.125,null,1048576],
    "gemini-3-flash":[0.5,3,0.05,null,1048576],
    "gemini-3-flash-preview":[0.5,3,0.05,null,1048576],
    "gemini-3-pro-image":[2,12,0.2,null,65536],
    "gemini-3-pro-image-preview":[2,12,0.2,null,65536],
    "gemini-3.1-flash-image":[0.5,3,0.05,null,65536],
    "gemini-3.1-flash-image-preview":[0.5,3,0.05,null,65536],
    "gemini-3.1-flash-lite":[0.25,1.5,0.025,null,1048576],
    "gemini-3.1-flash-lite-image":[0.25,1.5,0.025,null,65536],
    "gemini-3.1-flash-lite-preview":[0.25,1.5,0.025,null,1048576],
    "gemini-3.1-flash-live-preview":[0.75,4.5,null,null,131072],
    "gemini-3.1-pro":[2,12,0.2,2,1048576],
    "gemini-3.1-pro-high":[2,12,0.2,2,1048576],
    "gemini-3.1-pro-low":[2,12,0.2,2,1048576],
    "gemini-3.1-pro-preview":[2,12,0.2,2,1048576],
    "gemini-3.1-pro-preview-customtools":[2,12,0.2,2,1048576],
    "gemini-3.5-flash":[1.5,9,0.15,null,1048576],
    "gemini-3.5-flash-lite":[0.3,2.5,0.03,null,1048576],
    "gemini-3.6-flash":[0.75,3.75,0.075,null,1048576],
    "gemini-3.7-flash":[0.75,3.75,0.075,null,1048576],
    "gemini-3.8-flash":[0.75,3.75,0.075,null,1048576],
    "gemini-3.8-flash-cyber":[1.5,7.5,0.15,null,1048576],
    "gemini-3.8-live":[0.75,4.5,null,null,131072],
    "gemini-3.8-live-extended-thinking":[0.75,4.5,null,null,131072],
    "gemini-embedding-001":[0.15,0,null,null,2048],
    "gemini-embedding-2":[0.2,0,null,null,8192],
    "gemini-embedding-2-preview":[0.2,0,null,null,8192],
    "gemini-exp-1206":[0.3,2.5,0.03,null,1048576],
    "gemini-flash-experimental":[0,0,null,null,1000000],
    "gemini-flash-latest":[0.75,3.75,0.075,null,1048576],
    "gemini-flash-lite-latest":[0.3,2.5,0.03,null,1048576],
    "gemini-live-2.5-flash-native-audio":[0.5,2,null,null,131072],
    "gemini-live-2.5-flash-preview-native-audio-09-2025":[0.5,2,null,null,1048576],
    "gemini-nano-banana-2.1":[1.5,7.5,0.15,null,131072],
    "gemini-omni-flash-preview":[1.5,9,null,null,1048576],
    "gemini-pro-latest":[2,12,0.2,null,1048576],
    "gemini-robotics-er-1.5-preview":[0.3,2.5,0,null,1048576],
    "gemini-robotics-er-2-preview":[1,5,0.1,null,131072],
    "glm-5":[0.589613950266,2.6532627762,0.147403487567,0.589613950266,200000],
    "glm-5-turbo":[0.737017437833,3.24287672646,0.17688418508,0.737017437833,200000],
    "glm-5.1":[1.4,4.4,0.28,1,81920],
    "glm-5.2":[1.17922790053,4.12729765186,0.294806975133,1.17922790053,1000000],
    "glm-5.3":[1.4,4.4,0.26,null,0],
    "gpt-3.5-turbo":[0.5,1.5,null,null,16385],
    "gpt-3.5-turbo-0125":[0.5,1.5,null,null,16385],
    "gpt-3.5-turbo-1106":[1,2,null,null,16385],
    "gpt-3.5-turbo-16k":[3,4,null,null,16385],
    "gpt-3.5-turbo-instruct":[1.5,2,null,null,8192],
    "gpt-3.5-turbo-instruct-0914":[1.5,2,null,null,8192],
    "gpt-4":[30,60,null,null,8192],
    "gpt-4-0613":[30,60,null,null,8192],
    "gpt-4-1106-preview":[10,30,null,null,128000],
    "gpt-4-turbo":[10,30,null,null,128000],
    "gpt-4-turbo-2024-04-09":[10,30,null,null,128000],
    "gpt-4.1":[2,8,0.5,null,1047576],
    "gpt-4.1-2025-04-14":[2,8,0.5,null,1047576],
    "gpt-4.1-mini":[0.4,1.6,0.1,null,1047576],
    "gpt-4.1-mini-2025-04-14":[0.4,1.6,0.1,null,1047576],
    "gpt-4.1-nano":[0.1,0.4,0.025,null,1047576],
    "gpt-4.1-nano-2025-04-14":[0.1,0.4,0.025,null,1047576],
    "gpt-4o":[2.5,10,1.25,null,128000],
    "gpt-4o-2024-05-13":[5,15,null,null,128000],
    "gpt-4o-2024-08-06":[2.5,10,1.25,null,128000],
    "gpt-4o-2024-11-20":[2.5,10,1.25,null,128000],
    "gpt-4o-audio-preview-2024-12-17":[2.5,10,null,null,128000],
    "gpt-4o-audio-preview-2025-06-03":[2.5,10,null,null,128000],
    "gpt-4o-mini":[0.15,0.6,0.075,null,128000],
    "gpt-4o-mini-2024-07-18":[0.15,0.6,0.075,null,128000],
    "gpt-4o-mini-audio-preview-2024-12-17":[0.15,0.6,null,null,128000],
    "gpt-4o-mini-realtime-preview-2024-12-17":[0.6,2.4,0.3,null,128000],
    "gpt-4o-mini-search-preview":[0.15,0.6,0.075,null,128000],
    "gpt-4o-mini-search-preview-2025-03-11":[0.15,0.6,0.075,null,128000],
    "gpt-4o-mini-transcribe":[1.25,5,null,null,16000],
    "gpt-4o-mini-transcribe-2025-03-20":[1.25,5,null,null,16000],
    "gpt-4o-mini-transcribe-2025-12-15":[1.25,5,null,null,16000],
    "gpt-4o-mini-tts":[0.6,10,null,null,0],
    "gpt-4o-mini-tts-2025-03-20":[0.6,10,null,null,0],
    "gpt-4o-mini-tts-2025-12-15":[0.6,10,null,null,0],
    "gpt-4o-search-preview":[2.5,10,1.25,null,128000],
    "gpt-4o-search-preview-2025-03-11":[2.5,10,1.25,null,128000],
    "gpt-4o-transcribe":[2.5,10,null,null,16000],
    "gpt-4o-transcribe-diarize":[2.5,10,null,null,16000],
    "gpt-5":[1.25,10,0.125,null,272000],
    "gpt-5-2025-08-07":[1.25,10,0.125,null,272000],
    "gpt-5-chat":[1.25,10,0.125,null,128000],
    "gpt-5-chat-latest":[1.25,10,0.125,null,128000],
    "gpt-5-codex":[1.25,10,0.125,null,272000],
    "gpt-5-mini":[0.25,2,0.025,null,272000],
    "gpt-5-mini-2025-08-07":[0.25,2,0.025,null,272000],
    "gpt-5-nano":[0.05,0.4,0.005,null,272000],
    "gpt-5-nano-2025-08-07":[0.05,0.4,0.005,null,272000],
    "gpt-5-pro":[15,120,null,null,400000],
    "gpt-5-pro-2025-10-06":[15,120,null,null,400000],
    "gpt-5-search-api":[1.25,10,0.125,null,272000],
    "gpt-5-search-api-2025-10-14":[1.25,10,0.125,null,272000],
    "gpt-5.1":[1.25,10,0.125,null,272000],
    "gpt-5.1-2025-11-13":[1.25,10,0.125,null,272000],
    "gpt-5.1-chat-latest":[1.25,10,0.125,null,128000],
    "gpt-5.1-codex":[1.25,10,0.125,null,400000],
    "gpt-5.1-codex-max":[1.25,10,0.125,null,400000],
    "gpt-5.1-codex-mini":[0.25,2,0.025,null,400000],
    "gpt-5.2":[1.75,14,0.175,null,272000],
    "gpt-5.2-2025-12-11":[1.75,14,0.175,null,272000],
    "gpt-5.2-chat-latest":[1.75,14,0.175,null,128000],
    "gpt-5.2-codex":[1.75,14,0.175,null,272000],
    "gpt-5.2-pro":[21,168,null,null,272000],
    "gpt-5.2-pro-2025-12-11":[21,168,null,null,272000],
    "gpt-5.3-chat-latest":[1.75,14,0.175,null,128000],
    "gpt-5.3-codex":[1.75,14,0.175,null,272000],
    "gpt-5.3-codex-spark":[1.75,14,0.175,null,272000],
    "gpt-5.4":[2.5,15,0.25,null,1050000],
    "gpt-5.4-2026-03-05":[2.5,15,0.25,null,1050000],
    "gpt-5.4-mini":[0.75,4.5,0.075,null,272000],
    "gpt-5.4-mini-2026-03-17":[0.75,4.5,0.075,null,272000],
    "gpt-5.4-nano":[0.2,1.25,0.02,null,272000],
    "gpt-5.4-nano-2026-03-17":[0.2,1.25,0.02,null,272000],
    "gpt-5.4-pro":[30,180,null,null,1050000],
    "gpt-5.4-pro-2026-03-05":[30,180,null,null,1050000],
    "gpt-5.5":[5,30,0.5,null,1050000],
    "gpt-5.5-2026-04-23":[5,30,0.5,null,1050000],
    "gpt-5.5-cyber":[12.5,75,1.25,null,0],
    "gpt-5.5-cyber-preview":[12.5,75,1.25,null,0],
    "gpt-5.5-pro":[30,180,null,null,1050000],
    "gpt-5.5-pro-2026-04-23":[30,180,null,null,1050000],
    "gpt-5.6":[4,20,0.4,5,922000],
    "gpt-5.6-cyber":[12.5,75,1.25,15.625,400000],
    "gpt-5.6-luna":[0.2,1.2,0.02,0.25,922000],
    "gpt-5.6-sol":[5,30,0.5,6.25,922000],
    "gpt-5.6-terra":[2,12,0.2,2.5,922000],
    "gpt-6-astra":[10,50,1,12.5,922000],
    "gpt-6-astra-law":[10,50,1,null,922000],
    "gpt-6-cyber":[20,100,2,25,922000],
    "gpt-6-luna":[0.1,0.5,0.01,0.125,922000],
    "gpt-6-rosalind":[15,75,1.5,18.75,922000],
    "gpt-6-sol":[2,10,0.2,2.5,922000],
    "gpt-6.1-sol":[2,10,0.1,2.5,922000],
    "gpt-6.1-terra":[1,5,0.05,1.25,922000],
    "gpt-audio":[2.5,10,null,null,128000],
    "gpt-audio-1.5":[2.5,10,null,null,128000],
    "gpt-audio-2025-08-28":[2.5,10,null,null,128000],
    "gpt-audio-mini":[0.6,2.4,null,null,128000],
    "gpt-audio-mini-2025-10-06":[0.6,2.4,null,null,128000],
    "gpt-audio-mini-2025-12-15":[0.6,2.4,null,null,128000],
    "gpt-daybreak-blue-latest":[4,20,0.4,5,922000],
    "gpt-daybreak-red-latest":[12.5,75,1.25,15.625,400000],
    "gpt-image-1.5":[5,10,1.25,null,0],
    "gpt-image-1.5-2025-12-16":[5,10,1.25,null,0],
    "gpt-realtime":[4,16,0.4,null,32000],
    "gpt-realtime-1.5":[4,16,0.4,null,32000],
    "gpt-realtime-2":[4,24,0.4,null,128000],
    "gpt-realtime-2.1":[4,24,0.4,null,128000],
    "gpt-realtime-2.1-mini":[0.6,2.4,0.06,null,128000],
    "gpt-realtime-2025-08-28":[4,16,0.4,null,32000],
    "gpt-realtime-mini":[0.6,2.4,0.06,null,32000],
    "gpt-realtime-mini-2025-12-15":[0.6,2.4,0.06,null,128000],
    "gpt-rosalind-discovery":[5,25,0.5,null,0],
    "gpt-rosalind-research":[5,25,0.5,null,0],
    "grok-4.20-0309-non-reasoning":[1.25,2.5,0.2,null,1000000],
    "grok-4.20-0309-reasoning":[1.25,2.5,0.2,null,1000000],
    "grok-4.20-multi-agent-0309":[1.25,2.5,0.2,null,1000000],
    "grok-4.3":[1.25,2.5,0.2,null,1000000],
    "grok-4.5":[2,6,0.3,null,500000],
    "grok-4.6":[2,6,0.5,null,500000],
    "grok-build-0.1":[1,2,0.2,null,256000],
    "kimi-k2.5":[0.6,2.25,0.1,0.6,131072],
    "kimi-k2.6":[0.954,3.961,0.161,0.954,1000000],
    "kimi-k2.7-code":[0.958122669182,3.9798941643,0.191624533836,0.958122669182,262144],
    "kimi-k3":[2.94806975133,14.7403487567,0.294806975133,2.94806975133,1048576],
    "minimax-m2.7":[0.3,1.2,0.06,0.375,131072],
    "o1-2024-12-17":[15,60,7.5,null,200000],
    "o1-pro":[150,600,null,null,200000],
    "o1-pro-2025-03-19":[150,600,null,null,200000],
    "o3":[2,8,0.5,null,200000],
    "o3-2025-04-16":[2,8,0.5,null,200000],
    "o3-deep-research":[10,40,2.5,null,200000],
    "o3-deep-research-2025-06-26":[10,40,2.5,null,200000],
    "o3-mini":[1.1,4.4,0.55,null,200000],
    "o3-mini-2025-01-31":[1.1,4.4,0.55,null,200000],
    "o3-pro":[20,80,null,null,200000],
    "o3-pro-2025-06-10":[20,80,null,null,200000],
    "o4-mini":[1.1,4.4,0.275,null,200000],
    "o4-mini-2025-04-16":[1.1,4.4,0.275,null,200000],
    "o4-mini-deep-research":[2,8,0.5,null,200000],
    "o4-mini-deep-research-2025-06-26":[2,8,0.5,null,200000]
  };
  const FX=7.4326/1.1172;
  const protocols=["OpenAI Chat Completions","OpenAI Responses","Anthropic Messages","Gemini 原生"];
  const labels={auto:"自动",none:"关闭",minimal:"最低",low:"低",medium:"中",high:"高",xhigh:"极高",max:"最高",ultra:"Ultra"};
  const secrets=new Map();
  const titles={"model-library":"模型库",models:"具体型号",effort:"推理强度",connections:"模型与账号","connection-detail":"连接详情","model-accounts":"我的连接","model-vendor":"厂家连接","model-edit":"接口配置","model-account":"账号授权","model-delete":"移除连接","model-info":"型号详情",context:"上下文设置",usage:"用量与费用","model-rates":"价格管理","model-import":"导入价格","model-override":"手动单价","model-requests":"请求明细","model-usage-detail":"请求详情","model-filter":"筛选用量"};
  const EN={anthropic:"Claude",openai:"OpenAI",deepseek:"DeepSeek",gemini:"Gemini",openrouter:"OpenRouter",grok:"xAI"};
  const db=a=>a.state.modelDesk;
  const vendor=id=>VENDORS.find(v=>v[0]===id)||VENDORS[VENDORS.length-1];
  const vendorName=id=>EN[id]||vendor(id)[1];
  const ready=r=>!!r?.modelList?.length&&secrets.has(r.id)&&r.status==="已读取型号";
  const models=r=>r?.modelList||[];
  const modelOf=(r,id)=>models(r).find(x=>x[0]===id)||models(r)[0]||["","",""];
  const mk=(vendorId,id,name)=>({id,vendor:vendorId,name,status:"待连接",kind:"API Key",protocol:protocols[vendor(vendorId)[2]],url:vendor(vendorId)[3]||"",path:"models",output:4096,param:"max_tokens",mapping:{},modelList:[]});
  const format=n=>Number(n||0).toLocaleString("zh-CN");
  const compact=n=>n>=1e6?`${+(n/1e6).toFixed(2)}M`:n>=1000?`${+(n/1000).toFixed(1)}k`:format(n);
  const money=n=>Number(n).toLocaleString("zh-CN",{style:"currency",currency:"CNY",minimumFractionDigits:n===0||n>=1?2:4,maximumFractionDigits:n===0||n>=1?2:4});
  const freshId=()=>globalThis.crypto?.randomUUID?.()||`${Date.now().toString(36)}${Math.random().toString(36).slice(2)}`;
  const date=(n=Date.now())=>{const d=new Date(n);return `${d.getFullYear()}-${String(d.getMonth()+1).padStart(2,"0")}-${String(d.getDate()).padStart(2,"0")}`;};
  const daysAgo=n=>{const d=new Date(); d.setDate(d.getDate()-n);return date(d);};
  const status=(a,txt)=>{const el=a.$("mu-status");if(el){el.textContent=txt;el.focus({preventScroll:true});}else a.toast(txt);};
  const statusBox='<p id="mu-status" class="mu-status" role="status" tabindex="-1"></p>';
  const opt=(a,list,sel)=>list.map(([k,v])=>`<option value="${a.esc(k)}"${k===sel?" selected":""}>${a.esc(v)}</option>`).join("");
  const select=(a,id,label,list,val)=>`<label class="mu-field">${a.esc(label)}<select id="${id}">${opt(a,list,val)}</select></label>`;
  const input=(a,id,label,value="",attrs="")=>`<label class="mu-field">${a.esc(label)}<input id="${id}" value="${a.esc(value)}" ${attrs}></label>`;
  const check=(a,id,label,on)=>`<label class="mu-check"><span>${a.esc(label)}</span><input type="checkbox" id="${id}"${on?" checked":""}></label>`;
  const summary=(a,k,val)=>`<div class="mu-meta"><span>${a.esc(k)}</span><strong>${a.esc(val)}</strong></div>`;
  const bt=(a,label,act,val="")=>`<button type="button" class="mu-link" ${a.action(act,val)}>${a.esc(label)}</button>`;
  const anchor=(a,route,v,label,sub="",tail="")=>a.row(label,"md-open",JSON.stringify([route,v]),"",sub,tail);
  const formDetails=(label,content)=>`<details class="mu-details"><summary>${label}</summary>${content}</details>`;
  const apiRecords=a=>db(a).records;
  const conn=(a,id)=>apiRecords(a).find(r=>r.id===id);
  const options=r=>r?models(r).map(m=>[m[0],m[1]]):[];
  const prefs=(a,r,id)=>Object.assign({limit:null,auto:true,threshold:80},...["p:"+r.vendor,"c:"+r.id,`m:${r.id}:${id}`].map(k=>db(a).prefs[k]));
  const positive=(...values)=>values.find(v=>Number.isSafeInteger(v)&&v>0);
  function catalogueInfo(model,protocol){
    const meta=model.metadata||{};
    const info={};
    const total=positive(model.context_length,model.context_window,model.top_provider?.context_length,meta.context_length,meta.context_window);
    const input=positive(model.max_input_tokens,model.inputTokenLimit,meta.max_input_tokens,meta.inputTokenLimit);
    const output=positive(model.max_output_tokens,model.outputTokenLimit,model.max_completion_tokens,model.top_provider?.max_completion_tokens,
      protocol===protocols[2]&&model.max_tokens,meta.max_output_tokens,meta.outputTokenLimit);
    if(total)info.total=total;
    if(input)info.input=input;
    if(output)info.output=output;
    const declarations=[model,model.capabilities,model.supported_features,meta,meta.capabilities].filter(Boolean);
    if(declarations.some(d=>d.supports_reasoning===false||d.reasoning===false||d.effort===false||d.effort?.supported===false)){
      info.effortDisabled=true;
      return info;
    }
    let modes=[];
    if(protocol===protocols[2]){
      const flags=model.capabilities?.effort;
      modes=["low","medium","high","xhigh","max"].filter(k=>flags?.[k]?.supported===true);
    }else if(protocol===protocols[0]||protocol===protocols[1]){
      const arrays=declarations.flatMap(d=>[d.supported_reasoning_efforts,d.reasoning_efforts,d.reasoning_levels,
        d.reasoning?.efforts,d.reasoning?.levels,d.reasoning?.supported_efforts]).filter(Array.isArray);
      modes=arrays.flat().filter(k=>typeof k==="string"&&k!=="auto"&&Object.hasOwn(labels,k));
    }
    if(modes.length)info.efforts=[...new Set(modes)];
    return info;
  }
  function budget(a,r,id){
    const p=prefs(a,r,id),info=modelOf(r,id)[3]||{};
    // An input-only limit already excludes output. Deduct an output reserve only from a shared window.
    const independent=!info.total&&!!info.input;
    const reference=PRICES[id]?.[4];
    const cap=info.total||info.input||reference||32768;
    const limit=Math.min(cap,p.limit||cap);
    const outputCap=Math.min(r.output||4096,info.output||Infinity);
    const reserve=independent?outputCap:Math.min(outputCap,Math.max(1,Math.floor(limit/4)));
    const room=independent?limit:Math.min(info.input||Infinity,Math.max(0,limit-reserve));
    const source=info.total?"接口总窗口":info.input?"接口输入上限":reference?"参考表窗口":"本机回退预算";
    return {...p,cap,limit,room,reserve,source,independent,info};
  }
  function selection(a){
    const s=db(a),c=a.current(); let sel=c.mdChoice;
    const previous=conn(a,sel?.r);
    // The key lasts only for this page. Keep the conversation's choice until its connection returns.
    if(previous&&!ready(previous))return {r:"",m:"",e:"auto"};
    if(!previous||!models(previous).some(m=>m[0]===sel.m)){
      const r=conn(a,s.defaultId);const best=ready(r)?r:apiRecords(a).find(ready);
      c.mdChoice=sel=best?{r:best.id,m:models(best).some(m=>m[0]===s.defaultModel)?s.defaultModel:models(best)[0][0],e:"auto"}:{r:"",m:"",e:"auto"};
    }
    const selected=conn(a,sel.r);
    if(selected&&!levels(selected,sel.m).includes(sel.e))sel.e="auto";
    return sel;
  }
  function sync(a){
    const s=selection(a),r=conn(a,s.r);
    a.state.provider=r?vendorName(r.vendor):"模型库";
    a.state.model=r?modelOf(r,s.m)[1]:"选择型号";
    a.state.effort=labels[s.e]||s.e;
  }
  function setChoice(a,r,m,e){
    const c=a.current(),previous=c.mdChoice;
    const same=previous?.r===r.id&&previous.m===m;
    c.mdChoice={r:r.id,m,e:e??(same?previous.e:"auto")};sync(a);a.persist();a.composer();
  }
  function describeModel(a,choice){
    if(!choice?.m)return;
    const r=conn(a,choice.r);
    return {
      vendor:r?vendorName(r.vendor):"",
      name:models(r).find(row=>row[0]===choice.m)?.[1]||choice.m,
      effort:choice.e==="auto"?"":labels[choice.e]||""
    };
  }
  function effectiveRates(a,r,id){
    const d=db(a),x=d.priceOverrides[`${r.id}|${id}`]||d.priceOverrides[`${r.id}|`];
    if(x)return {unit:x.rates,source:"自定参考价"};
    const imported=d.imported[id]; const reference=imported||PRICES[id];
    if(!reference) return {unit:null,source:"未提供单价"};
    return {unit:reference.slice(0,4).map((n,i)=> (n??reference[0])*FX),source:imported?"导入的参考价":"sub2api 参考价"};
  }
  const calcCost=(unit,input,output,cached=0,written=0)=>unit?((input-cached-written)*unit[0]+output*unit[1]+cached*unit[2]+written*unit[3])/1e6:null;
  function addEvent(a,r,model,thread,purpose,tokens,day=date()){
    const [inputT,output,cached,written]=tokens;
    const {unit,source}=effectiveRates(a,r,model);
    const cost=calcCost(unit,inputT,output,cached,written),entry={id:freshId(),date:day,time:new Date().toLocaleTimeString("zh-CN",{hour:"2-digit",minute:"2-digit"}),cid:r.id,relay:r.name,provider:vendorName(r.vendor),model,thread,purpose,input:inputT,output,cached,written,cost,source};
    db(a).ledger.unshift(entry);return {entry,unit};
  }
  function init(a){
    a.$("screen-overlay").addEventListener("input",event=>{
      if(event.target.id!=="find-provider") return;
      const query=event.target.value.trim().toLocaleLowerCase();
      const body=event.target.closest(".panel-body");
      let count=0;
      for(const item of body.querySelectorAll(".vendor-option")){
        item.hidden=!item.dataset.search.toLocaleLowerCase().includes(query);
        if(!item.hidden) count++;
      }
      body.querySelector(".vendor-result").textContent=!query?"选择厂家，添加 API 或中转站":
        count?`找到 ${count} 个平台`:"没找到匹配的平台，可尝试“其他兼容平台”";
    });
    if(!db(a)?.liveConnections){
      const old=db(a), drafts=(old?.records||[]).filter(r=>r.kind==="API Key"&&!["o","a","d"].includes(r.id)).map(r=>({...mk(r.vendor,r.id,r.name),url:r.url,protocol:r.protocol}));
      a.state.modelDesk={liveConnections:true,records:drafts,defaultId:"",prefs:{},ledger:[],priceOverrides:old?.priceOverrides||{},imported:old?.imported||{}};
    }
    for(const r of apiRecords(a))r.status="待连接";
    sync(a);
  }
  function sessionUsage(a,c){
    const events=db(a).ledger.filter(e=>e.thread===c.id);
    return {tokens:events.reduce((n,e)=>n+e.input+e.output,0),fee:events.reduce((n,e)=>n+(fee(e)??0),0),pending:events.some(e=>fee(e)==null),events};
  }
  const textTokens=t=>{let n=0;for(const ch of (t||""))n+=ch.codePointAt(0)>127?1:.25;return Math.ceil(n);};
  function weight(m){
    const f=m.file;
    const attachment=f?textTokens(f.name)+(f.text?textTokens(f.text):f.kind==="image"?128:0):textTokens(m.attachment);
    return 4+textTokens(m.text)+attachment;
  }
  const occupancy=c=>c.messages.filter(m=>!m.pending&&!m.failed).reduce((n,m)=>n+weight(m),0);
  function composeStrip(a){
    const s=selection(a),r=conn(a,s.r);const c=a.current(),u=sessionUsage(a,c);
    if(!r){
      if(!c.messages.length)return "";
      return `<div class="mu-strip">${bt(a,"连接模型","md-open",JSON.stringify(["connections",""]))}</div>`;
    }
    const used=occupancy(c,r),{room}=budget(a,r,s.m);
    return `<div class="mu-strip"><button type="button" ${a.action("go","context")} aria-label="设置上下文长度与裁剪" title="估算输入 / 可用输入预算"><i style="--mu-used:${Math.min(100,used/Math.max(1,room)*100)}%"></i>上下文 ≈${compact(used)} / ${compact(room)}</button><button type="button" ${a.action("md-session-usage")} title="查看当前对话用量">本对话 ${!u.events.length?"暂无用量回执":u.pending&&u.events.every(e=>fee(e)==null)?"待补价":money(u.fee)+(u.pending?" +":"")}</button></div>`;
  }
  function beforeSend(a,message){
    const s=selection(a),r=conn(a,s.r);
    if(!ready(r)){a.toast("请先连接模型，草稿已保留");a.go("connections");return false;}
    if(message.attachment&&!["txt","md"].includes(message.file?.kind)){a.toast("请重新选择 TXT 或 Markdown 文件");return false;}
    message.requestModel={r:r.id,m:s.m,e:s.e};return true;
  }
  function endpoint(r,path){
    const base=new URL(r.url.replace(/\/+$/,"")+"/"),target=new URL(path,base);
    if(base.protocol!=="https:"||base.username||base.password||base.hash||base.search||target.origin!==base.origin||!target.pathname.startsWith(base.pathname)||target.search||target.hash)throw Error("请填写 HTTPS 接口地址和同一服务内的相对路径。");
    return target.href;
  }
  async function upstreamRequest(r,key,path,body,signal){
    const headers={Accept:"application/json"};
    if(r.protocol===protocols[2])Object.assign(headers,{"x-api-key":key,"anthropic-version":"2023-06-01","anthropic-dangerous-direct-browser-access":"true"});
    else if(r.protocol===protocols[3])headers["x-goog-api-key"]=key;
    else headers.Authorization="Bearer "+key;
    if(body)headers["Content-Type"]="application/json";
    const url=endpoint(r,path);
    let response;
    try{response=await fetch(url,{method:body?"POST":"GET",headers,body:body?JSON.stringify(body):undefined,signal,redirect:"error",credentials:"omit",cache:"no-store",referrerPolicy:"no-referrer"});}
    catch(error){if(signal?.aborted)throw Error("请求已结束，请重试。");throw Error("无法连接接口。请检查地址、网络，以及服务是否允许网页跨域访问。");}
    if(!response.ok){const reason={401:"请重新填写 API Key",403:"请检查 API Key 的访问权限",404:"请检查地址、路径和型号",429:"请检查额度或稍后重试"}[response.status];throw Error(`接口返回 HTTP ${response.status}。${reason||"请检查服务状态并重试"}。`);}
    try{return await response.json();}catch{throw Error("接口返回的内容不是有效的 JSON。");}
  }
  function messageContent(m){return [m.text,m.file?`附件《${m.file.name}》\n${m.file.text||""}`:""].filter(Boolean).join("\n\n");}
  async function reply(a,c,msg,history,signal,purpose="聊天"){
    const {r:id,m:model,e}=msg.requestModel,r=conn(a,id),key=secrets.get(id);
    if(!ready(r)||!key)throw Error("请重新连接模型后重试。");
    const nickname=a.state.personal?.nicknames?.[a.state.character];
    const notes=purpose==="聊天"?[a.state.mobileSystem?.projects?.[c.project]?.prompt,nickname&&`用户希望你称呼其为：${nickname}`,a.state.personal?.style&&`回复风格：${a.state.personal.style}`,a.state.memoryOn&&a.state.memories?.length?`用户保存的记忆：\n${a.state.memories.join("\n")}`:""].filter(Boolean).join("\n"):"";
    let messages=history.filter(m=>!m.failed&&!m.pending).map(m=>({role:m.role==="bot"?"assistant":"user",content:messageContent(m)})).filter(m=>m.content);
    const b=budget(a,r,model),{reserve,room}=b;
    let tokens=messages.reduce((sum,m)=>sum+textTokens(m.content)+4,textTokens(notes));
    while(b.auto&&messages.length>1&&tokens>room*b.threshold/100){tokens-=textTokens(messages[0].content)+4;messages.shift();while(messages[0]?.role==="assistant"){tokens-=textTokens(messages[0].content)+4;messages.shift();}}
    if(tokens>room)throw Error("对话超过输入预算，请缩短内容或调整上下文设置。");
    let path,body;
    const effort=effortMapping(r,model)[e];
    if(r.protocol===protocols[2]){path="messages";body={model,messages,max_tokens:reserve};if(notes)body.system=notes;if(effort)body.output_config={effort};}
    else if(r.protocol===protocols[3]){path=`models/${encodeURIComponent(model)}:generateContent`;body={contents:messages.map(m=>({role:m.role==="assistant"?"model":"user",parts:[{text:m.content}]})),generationConfig:{maxOutputTokens:reserve}};if(notes)body.systemInstruction={parts:[{text:notes}]};}
    else if(r.protocol===protocols[1]){path="responses";body={model,input:messages,max_output_tokens:reserve,store:false};if(notes)body.instructions=notes;if(effort)body.reasoning={effort};}
    else{path="chat/completions";body={model,messages:notes?[{role:"system",content:notes},...messages]:messages,[r.param]:reserve};if(effort)body.reasoning_effort=effort;}
    const data=await upstreamRequest(r,key,path,body,signal);
    const usage=data.usage||data.usageMetadata;
    if(usage){
      let input=usage.input_tokens??usage.prompt_tokens??usage.promptTokenCount,output=usage.output_tokens??usage.completion_tokens??usage.candidatesTokenCount;
      const cached=usage.cache_read_input_tokens??usage.input_tokens_details?.cached_tokens??usage.prompt_tokens_details?.cached_tokens??usage.cachedContentTokenCount??0,written=usage.cache_creation_input_tokens??0;
      if(r.protocol===protocols[2]&&Number.isFinite(input))input+=cached+written;
      if(r.protocol===protocols[3]&&Number.isFinite(output))output+=usage.thoughtsTokenCount||0;
      if([input,output,cached,written].every(n=>Number.isSafeInteger(n)&&n>=0)&&cached+written<=input){addEvent(a,r,model,purpose==="聊天"?c.id:null,purpose,[input,output,cached,written]);a.persist();}
    }
    let content;
    if(r.protocol===protocols[1])content=data.output?.flatMap(x=>x.content||[]).filter(x=>x.type==="output_text"||x.type==="refusal").map(x=>x.text||x.refusal).join("\n");
    else if(r.protocol===protocols[2])content=data.content?.filter(x=>x.type==="text").map(x=>x.text).join("\n");
    else if(r.protocol===protocols[3])content=data.candidates?.[0]?.content?.parts?.filter(x=>!x.thought).map(x=>x.text||"").join("");
    else content=data.choices?.[0]?.message?.content;
    if(typeof content!=="string"||!content.trim())throw Error("模型没有返回文本回复，请检查所选型号。");
    return content;
  }
  window.pdModels={reply,describeModel,hasConnection:a=>apiRecords(a).some(ready)};
  let filters={period:"今天",group:"厂家",cid:"",model:"",thread:"",from:"",through:""};
  const periodOpts=["今天","7 天","30 天","全部","自定"];
  const routes={},actions={};
  const aliases={anthropic:"Anthropic Claude",openai:"OpenAI GPT ChatGPT",gemini:"Google Gemini",deepseek:"DeepSeek 深度求索",qwen:"阿里 通义 千问",doubao:"豆包 字节跳动",custom:"自定义 中转站"};
  routes.connections=a=>{
    const records=apiRecords(a);
    const list=VENDORS.map(([id,name])=>{
      const readyCount=records.filter(r=>r.vendor===id&&ready(r)).length;
      const target=JSON.stringify(["model-vendor",id]);
      return `<button type="button" class="choice vendor-option" ${a.action("md-open",target)} data-search="${a.esc([name,id,aliases[id]].join(" "))}">
        <span class="vendor-monogram" aria-hidden="true">${a.esc(id==="anthropic"?"C":id==="custom"?"+":id[0].toUpperCase())}</span>
        <span class="grow">${a.esc(name)}</span>${readyCount?`<span class="trailing">${readyCount} 已连接</span>`:""}${a.ico("chevron-right",16)}</button>`;
    }).join("");
    return a.row("我的连接","go","model-accounts","layers","管理账号、中转站和默认模型",String(records.length))+
      `<label class="vendor-search">${a.ico("search",18)}<input type="search" id="find-provider" aria-label="搜索厂家" placeholder="搜索厂家或平台" autocomplete="off"></label>
       <p class="vendor-result" aria-live="polite">选择厂家，添加 API 或中转站</p>
       <div class="vendor-list">${list}</div>`;
  };
  routes["model-accounts"]=a=>apiRecords(a).map(r=>anchor(a,"connection-detail",r.id,r.name,`${r.kind} · ${r.status}`,db(a).defaultId===r.id?"默认":"")).join("")+(!apiRecords(a).length?a.note("暂时没有连接。"):"")+a.row("添加连接","go","connections","plus");
  Object.assign(titles,{"model-roles":"模型分工与备用","model-probe":"模型能力检查"});
  routes["model-roles"]=a=>a.note("在连接详情中选择默认连接，在对话中可单独切换型号。")+a.goRow("我的连接","model-accounts","layers");
  routes["model-probe"]=(a,id)=>{const r=conn(a,id);if(!ready(r))return a.note("请先连接并获取型号。");return a.heading(r.name)+select(a,"mu-probe-model","测试型号",options(r),r.testId)+a.note("将向此型号发送一条简短消息，服务商可能按请求计费。")+a.solid("测试文本回复","md-probe",id)+statusBox;};
  actions["md-probe"]=async(a,id,btn)=>{const model=a.$("mu-probe-model").value;btn.disabled=true;status(a,"正在等待模型回复…");try{const msg={role:"user",text:"请回复：连接正常",requestModel:{r:id,m:model}};const text=await reply(a,a.current(),msg,[msg],AbortSignal.timeout(30000),"接口测试");status(a,`模型回复：${text.slice(0,200)}`);}catch(e){status(a,e.message);}finally{btn.disabled=false;}};
  routes["model-vendor"]=(a,id)=>{
    const rs=apiRecords(a).filter(r=>r.vendor===id);return a.heading(vendor(id)[1])+rs.map(r=>anchor(a,"connection-detail",r.id,r.name,`${r.kind} · ${r.status}`,r.id===db(a).defaultId?"默认":"")).join("")+
      anchor(a,"model-edit",`new:${id}`,"添加 API 或中转站","独立名称、地址和密钥")+
      a.note("密钥仅供当前页面向所填接口发起请求。关闭或刷新页面后需重新输入。");
  };
  routes["model-account"]=(a,id)=>a.note("网页使用 API Key 连接。请向服务商获取密钥，或在 Android 版使用支持的账号授权。")+anchor(a,"model-edit",`new:${id}`,"配置 API 接口");
  routes["connection-detail"]=(a,id)=>{
    const r=conn(a,id);if(!r)return a.note("连接已移除。");
    return a.heading(r.name)+summary(a,"状态",r.status)+summary(a,"厂家",vendorName(r.vendor))+summary(a,"方式",r.kind)+summary(a,"协议",r.protocol)+summary(a,"接口地址",r.url)+
      anchor(a,"model-edit",r.id,"编辑接口与密钥")+anchor(a,"model-probe",r.id,"测试文本回复")+
      (ready(r)?a.row("设为默认连接","md-default",r.id,"check","用于新对话",db(a).defaultId===r.id?"已选":"")+a.row("本对话使用这个连接","md-use",r.id,"message-circle"):"")+
      anchor(a,"model-delete",id,r.kind==="账号授权"?"退出并移除授权":"移除连接");
  };
  actions["md-default"]=(a,id)=>{if(!ready(conn(a,id)))return;db(a).defaultId=id;db(a).defaultModel=models(conn(a,id))[0][0];a.refresh();a.toast("默认连接已保存");};
  actions["md-use"]=(a,id)=>{const r=conn(a,id);if(!ready(r))return;setChoice(a,r,models(r)[0][0]);a.close();a.toast("已切换本对话的连接");};
  routes["model-delete"]=(a,id)=>a.heading(conn(a,id)?.name||"连接")+a.note("已产生的本机用量记录会保留。")+a.solid("确认移除","md-remove",id)+a.row("保留连接","back","","arrow-left");
  actions["md-remove"]=(a,id)=>{secrets.delete(id);db(a).records=apiRecords(a).filter(r=>r.id!==id);if(db(a).defaultId===id)db(a).defaultId=apiRecords(a).find(ready)?.id||"";a.composer();a.persist();a.back();a.back();a.toast("已移除");};
  function editor(a,id){return id.startsWith("new:")?mk(id.slice(4),"",`${vendorName(id.slice(4))} · 自定义`,"草稿"):conn(a,id);}
  routes["model-edit"]=(a,id)=>{
    const r=editor(a,id);if(!r)return a.note("连接不存在。");
    return input(a,"mu-name","连接名称",r.name,'maxlength="48"')+input(a,"mu-url","API 基础地址",r.url,'type="url" inputmode="url"')+
      input(a,"mu-key","API Key","",`type="password" autocomplete="off" placeholder="${secrets.has(r.id)?"当前地址已输入，可留空保留":"输入服务商提供的密钥"}"`)+select(a,"mu-protocol","请求协议",protocols.map(p=>[p,p]),r.protocol)+
      formDetails("高级设置",input(a,"mu-path","模型列表路径",r.path,'maxlength="120"')+input(a,"mu-output","最大输出 Token",r.output,'type="number" min="1" max="2000000"')+
      select(a,"mu-param","聊天协议的输出参数",["max_tokens","max_completion_tokens"].map(n=>[n,n]),r.param)+`<label class="mu-field">OpenAI 推理档位映射（JSON）<textarea id="mu-map" rows="2">${a.esc(JSON.stringify(r.mapping||{}))}</textarea></label>`)+
      a.solid("连接并获取型号","md-save",JSON.stringify([id,true]),"circle-check")+a.row("保存配置","md-save",JSON.stringify([id,false]),"file-text")+
      a.note("密钥仅在当前页面使用。请确认接口地址属于你信任的服务商。")+statusBox;
  };
  actions["md-save"]=async(a,v,btn)=>{
    const [id,test]=JSON.parse(v),old=editor(a,id);if(!old)return;
    const val=k=>a.$(k).value.trim(),address=val("mu-url").replace(/\/+$/,""),name=val("mu-name"),path=val("mu-path"),output=Number(val("mu-output"));
    if(!name||!address||!path||!Number.isInteger(output)||output<1||output>2e6)return status(a,"请填写名称、地址、型号列表路径和有效的输出上限。");
    let mapping;
    try{mapping=JSON.parse(val("mu-map")||"{}");if(!mapping||Array.isArray(mapping)||typeof mapping!=="object"||Object.entries(mapping).some(([k,x])=>k==="auto"||!Object.hasOwn(labels,k)||typeof x!=="string"||!x.trim()||x.length>128))throw Error();}catch{return status(a,"请填写有效的推理档位 JSON 对象。自动档无需映射。");}
    const record={...old,id:old.id||freshId(),name,url:address,path,output,param:val("mu-param"),protocol:val("mu-protocol"),mapping,status:"待连接",modelList:[]};
    const sameEndpoint=old.url===address&&old.protocol===record.protocol;
    const key=val("mu-key")||(sameEndpoint?secrets.get(old.id):"");
    if(test&&!key)return status(a,"请输入此服务的 API Key。");
    btn.disabled=true;
    try{
      endpoint(record,path);
      if(test){
        status(a,"正在向接口获取型号…");const data=await upstreamRequest(record,key,path,null,AbortSignal.timeout(20000));
        const list=record.protocol===protocols[3]?data.models:data.data;
        if(!Array.isArray(list))throw Error("接口未返回型号列表，请检查协议和列表路径。");
        const ids=new Set();
        record.modelList=list.flatMap(m=>{
          if(!m||typeof m!=="object")return [];
          const raw=record.protocol===protocols[3]?m.name:m.id;
          if(typeof raw!=="string")return [];
          const name=(record.protocol===protocols[3]?raw.replace(/^models\//,""):raw).trim();
          if(!name||Object.hasOwn(Object.prototype,name)||ids.has(name))return [];
          if(record.protocol===protocols[3]&&Array.isArray(m.supportedGenerationMethods)&&!m.supportedGenerationMethods.includes("generateContent"))return [];
          ids.add(name);
          const label=[m.displayName,m.display_name].find(value=>typeof value==="string"&&value.trim());
          const info=catalogueInfo(m,record.protocol);
          const row=[name,label||name,""];
          if(Object.keys(info).length)row.push(info);
          return [row];
        });
        if(!record.modelList.length)throw Error("服务没有返回可用型号，请检查密钥权限。");
        record.status="已读取型号";
      }
      if(!btn.isConnected)return;
      if(old.id){const i=apiRecords(a).findIndex(r=>r.id===old.id);if(i<0)return;apiRecords(a)[i]=record;}else apiRecords(a).push(record);
      if(key)secrets.set(record.id,key);else secrets.delete(record.id);
      if(test&&!db(a).defaultId){db(a).defaultId=record.id;db(a).defaultModel=record.modelList[0][0];}
      a.persist();a.composer();if(btn.isConnected){a.back();a.toast(test?`已获取 ${record.modelList.length} 个型号`:"已保存配置");}
    }catch(error){
      if(!btn.isConnected)return;
      let detail="";
      if(old.id&&test){
        if(sameEndpoint&&old.path===path){secrets.delete(old.id);old.status="待连接";a.persist();a.composer();}
        else detail=" 更改尚未保存。";
      }
      status(a,(error.message||"连接失败，请重试。")+detail);
    }finally{btn.disabled=false;}
  };
  routes["model-library"]=a=>{
    const ids=[...new Set(apiRecords(a).filter(ready).map(r=>r.vendor))];return ids.map(id=>a.row(vendorName(id),"md-library",id,"layers",apiRecords(a).filter(r=>ready(r)&&r.vendor===id).map(r=>r.name).join(" · "))).join("")+(!ids.length?a.note("请先连接并获取型号。"):"")+a.row("管理连接","go","connections","plus");
  };
  actions["md-library"]=(a,id)=>{const s=selection(a),r=apiRecords(a).find(x=>ready(x)&&x.vendor===id&&x.id===s.r)||apiRecords(a).find(x=>ready(x)&&x.vendor===id);if(r)a.go("models",r.id);};
  function selectedRecord(a,id){return conn(a,id)||conn(a,selection(a).r);}
  routes.models=(a,id)=>{
    const r=selectedRecord(a,id);if(!ready(r))return routes["model-library"](a);
    const alternatives=apiRecords(a).filter(x=>x.vendor===r.vendor&&ready(x));
    return a.heading(vendorName(r.vendor))+`<div class="mu-records">${alternatives.map(x=>bt(a,(r.id===x.id?"✓ ":"")+x.name,"md-show-models",x.id)).join("")}</div>`+
      input(a,"mu-find-model","查找型号","","type=\"search\" placeholder=\"名称或原始 ID\"")+
      models(r).map(m=>`<div class="mu-model" data-mu-find="${a.esc(`${m[0]} ${m[1]}`.toLowerCase())}">${a.row(m[1],"md-model",JSON.stringify([r.id,m[0]]),"",m[0],"",selection(a).r===r.id&&selection(a).m===m[0]?"check":"")}${bt(a,"详情","md-open",JSON.stringify(["model-info",JSON.stringify([r.id,m[0]])]))}</div>`).join("")+
      `<p id="mu-model-empty" class="panel-note" hidden>没有匹配的型号。</p>`+a.row("其他已连接厂家","go","model-library","layers");
  };
  actions["md-show-models"]=(a,id)=>a.go("models",id);
  actions["md-model"]=(a,v)=>{const [id,m]=JSON.parse(v),r=conn(a,id);if(!ready(r))return;setChoice(a,r,m);a.close();a.toast(`已选择 ${modelOf(r,m)[1]}`);};
  function effortMapping(r,id){
    const info=modelOf(r,id)[3]||{},mapping=Object.create(null);
    if(info.effortDisabled||r.protocol===protocols[3])return mapping;
    for(const k of info.efforts||[])if(k!=="auto"&&Object.hasOwn(labels,k))mapping[k]=k;
    if(r.protocol===protocols[0]||r.protocol===protocols[1]){
      for(const [k,wire] of Object.entries(r.mapping||{})){
        if(k!=="auto"&&Object.hasOwn(labels,k)&&typeof wire==="string"&&wire.trim())mapping[k]=wire.trim();
      }
    }
    return mapping;
  }
  function levels(r,m){const mapping=effortMapping(r,m);return ["auto",...Object.keys(labels).filter(k=>Object.hasOwn(mapping,k))];}
  routes["model-info"]=(a,v)=>{
    const [id,m]=JSON.parse(v),r=conn(a,id);if(!r)return "";const md=modelOf(r,m),ref=effectiveRates(a,r,m);
    const b=budget(a,r,m);
    return a.heading(md[1])+summary(a,"模型 ID",m)+summary(a,"来源中转站",r.name)+summary(a,"请求协议",r.protocol)+summary(a,b.source,format(b.cap))+
      (b.info.input&&!b.independent?summary(a,"接口输入上限",format(b.info.input)):"")+(b.info.output?summary(a,"接口输出上限",format(b.info.output)):"")+
      summary(a,"推理档位",levels(r,m).map(x=>labels[x]).join(" / "))+summary(a,"计价来源",ref.source)+a.row("选择此型号","md-model",v,"check");
  };
  function effortFrame(role,i,max){const frac=i/max,pose=frac===1?"wave":frac>.65?"walk":frac>.4?"look":i?"sit":"idle";return role==="dog"?"assets/pangdu-pup.webp":`assets/persona-${role}-${pose}.webp`;}
  routes.effort=a=>{
    const {r:id,m,e}=selection(a),r=conn(a,id);if(!r)return a.note("请先连接模型。");const modes=levels(r,m),i=Math.max(0,modes.indexOf(e));
    if(modes.length===1)return a.heading(modelOf(r,m)[1])+a.note("当前型号使用接口默认强度。"+([protocols[0],protocols[1]].includes(r.protocol)&&!modelOf(r,m)[3]?.effortDisabled?"可按服务商文档在连接的高级设置中填写档位。":""));
    const role=["dog","classic"].includes(a.state.character)?a.state.character:"sister",max=modes.length-1;
    return `<div class="mu-effort"><div class="mu-effort-stage" data-role="${role}" data-peak="${i===max}" style="--mu-speed:${1.9-i/max}s;--mu-tilt:${1+i*.9}deg"><img class="mu-effort-pet" alt="" src="${effortFrame(role,i,max)}"><span aria-hidden="true" class="mu-equip"></span></div><strong id="mu-effort-name">${a.esc(labels[modes[i]])}</strong><small>${a.esc(modelOf(r,m)[1])}</small></div><label class="mu-field" for="mu-effort">思考强度<input type="range" id="mu-effort" min="0" max="${max}" step="1" value="${i}" aria-valuetext="${a.esc(labels[modes[i]])}" data-labels="${a.esc(JSON.stringify(modes.map(k=>labels[k])))}"></label><div class="mu-ticks">${modes.map(k=>`<span>${a.esc(labels[k])}</span>`).join("")}</div>`+a.solid("应用到本对话","md-effort","","check");
  };
  actions["md-effort"]=(a)=>{const {r:id,m}=selection(a),r=conn(a,id);if(!r)return;setChoice(a,r,m,levels(r,m)[Number(a.$("mu-effort").value)]||"auto");a.back();};
  actions["md-open"]=(a,v)=>{const [route,id]=JSON.parse(v);a.go(route,id);};
  routes.context=a=>{
    const {r:id,m}=selection(a),r=conn(a,id);if(!r)return a.note("验证模型后即可设置。");
    const c=a.current(),p=prefs(a,r,m),b=budget(a,r,m),used=occupancy(c,r);
    return a.heading(modelOf(r,m)[1])+summary(a,"连接",r.name)+summary(a,b.source,format(b.cap)+" Token")+
      summary(a,"本对话估算输入 / 可用输入",`${format(used)} / ${format(b.room)}`)+summary(a,"请求最大输出",format(b.reserve))+
      input(a,"mu-limit",b.independent?"输入预算":"总窗口预算",p.limit??"",`type="number" min="${Math.min(256,b.cap)}" max="${b.cap}" placeholder="默认预算 · ${format(b.cap)}"`)+check(a,"mu-auto","自动裁剪较早消息",p.auto)+
      formDetails("高级设置",select(a,"mu-scope","保存范围",[["m","同一连接和型号"],["c","此中转站默认值"],["p","厂家默认值"]],"m")+
        input(a,"mu-thresh","裁剪阈值（%）",p.threshold,'type="number" min="50" max="95"')+bt(a,"清除此型号覆盖","md-inherit"))+
      a.solid("保存设置","md-context-save","","check")+a.note("超出阈值时，仅将最近的消息发送给模型，完整对话保存在本机。")+statusBox;
  };
  actions["md-context-save"]=a=>{const {r:id,m}=selection(a),r=conn(a,id),b=budget(a,r,m),val=a.$("mu-limit").value.trim(),limit=val?Number(val):null,t=Number(a.$("mu-thresh").value),min=Math.min(256,b.cap);if(limit!==null&&(!Number.isInteger(limit)||limit<min||limit>b.cap)||!Number.isInteger(t)||t<50||t>95)return status(a,`长度须为 ${format(min)} 至 ${format(b.cap)}，阈值须为 50 至 95。`);
    const keys={m:`m:${r.id}:${m}`,c:"c:"+r.id,p:"p:"+r.vendor};db(a).prefs[keys[a.$("mu-scope").value]]={limit,threshold:t,auto:a.$("mu-auto").checked};a.composer();a.refresh();status(a,"已保存；下次请求使用新预算。");};
  actions["md-inherit"]=a=>{const {r,m}=selection(a);delete db(a).prefs[`m:${r}:${m}`];a.composer();a.refresh();status(a,"已恢复继承");};
  const fee=e=>e.cost??e.reestimate?.cost??null;
  const total=(records)=>records.reduce((s,e)=>({n:s.n+1,tokens:s.tokens+e.input+e.output,cost:s.cost+(fee(e)??0),pending:s.pending+(fee(e)==null?1:0)}),{n:0,tokens:0,cost:0,pending:0});
  const costText=t=>!t.n?"暂无用量回执":t.n===t.pending?"待补价":money(t.cost)+(t.pending?` + ${t.pending} 笔待补价`:"");
  const groupCol={"厂家":"provider","中转站":"relay","型号":"model"};
  const threadName=(a,id)=>a.state.chats.find(c=>c.id===id)?.title||(id?"已移除的对话":"接口测试");
  function filtered(a){
    const f=filters,from=({"今天":daysAgo(0),"7 天":daysAgo(6),"30 天":daysAgo(29),"自定":f.from})[f.period],through=f.period==="自定"?f.through:date();
    return db(a).ledger.filter(e=>(!from||e.date>=from)&&(!through||e.date<=through)&&(!f.cid||e.cid===f.cid)&&(!f.model||e.model===f.model)&&(!f.thread||e.thread===f.thread));
  }
  function groups(records,key){const out=new Map();for(const e of records){(out.get(e[key])||out.set(e[key],[]).get(e[key])).push(e);}return [...out];}
  const toolsRow=(a,items)=>`<div class="mu-tools">${items.map(([label,act,val])=>bt(a,label,act,val)).join("")}</div>`;
  const periodButtons=(a)=>`<div class="mu-period">${periodOpts.map(p=>`<button ${a.action("md-period",p)} aria-pressed="${filters.period===p}">${a.esc(p)}</button>`).join("")}</div>`;
  const tabGroup=(a)=>`<div class="mu-period">${Object.keys(groupCol).map(p=>`<button ${a.action("md-group",p)} aria-pressed="${filters.group===p}">${a.esc(p)}</button>`).join("")}</div>`;
  function chart(a,records){
    if(!records.length)return a.note("当前范围没有服务商返回的用量记录。");
    const byDate=groups(records,"date").sort(([a],[b])=>a.localeCompare(b)),shown=byDate.slice(-10),peak=Math.max(...shown.map(([,rs])=>total(rs).tokens),1);
    const metric=(v,color)=>`<i style="--mu-share:${100*v}% ;--mu-bar:${color}"></i>`;
    const nums=records.reduce((x,e)=>[x[0]+e.input-e.cached-e.written,x[1]+e.cached+e.written,x[2]+e.output],[0,0,0]),sum=nums.reduce((n,x)=>n+x,0);
    return `<div class="mu-chart" aria-label="按有请求的日期统计 Token">${shown.map(([d,rs])=>{const n=total(rs).tokens;return `<div title="${d} · ${n} Token"><small>${compact(n)}</small><i style="--mu-h:${Math.max(3,Math.round(n/peak*36))}px"></i><small>${d.substring(5)}</small></div>`;}).join("")}</div>`+
      `<div class="mu-stack">${nums.map((n,i)=>metric(n/(sum||1),["var(--plum)","var(--sage)","#bd926b"][i])).join("")}</div><div class="mu-key">${["常规输入","缓存","输出"].map((l,i)=>`<span>${l} ${compact(nums[i])}</span>`).join("")}</div>`;
  }
  routes.usage=a=>{
    const records=filtered(a),t=total(records),grouped=groups(records,groupCol[filters.group]).sort((x,y)=>total(y[1]).cost-total(x[1]).cost);
    const active=[filters.thread?threadName(a,filters.thread):"",filters.cid?db(a).ledger.find(e=>e.cid===filters.cid)?.relay||conn(a,filters.cid)?.name:"",filters.model,filters.period==="自定"?`${filters.from||"不限"} ~ ${filters.through||"不限"}`:""].filter(Boolean);
    return periodButtons(a)+toolsRow(a,[["筛选"+(active.length?` · ${active.length}`:""),"go","model-filter"],["查看价格","go","model-rates"]])+ (active.length?`<div class="mu-applied">${a.esc(active.join(" · "))}${bt(a,"清除","md-reset-filters")}</div>`:"")+
      `<div class="mu-kpis"><div><small>估算费用 · 人民币</small><strong>${a.esc(costText(t))}</strong></div><div><small>Token</small><b>${compact(t.tokens)}</b></div><div><small>用量回执</small><b>${format(t.n)}</b></div></div>`+
      chart(a,records)+a.heading("费用分布")+tabGroup(a)+grouped.map(([name,rs])=>anchor(a,"model-requests",JSON.stringify([groupCol[filters.group],name]),name,`${format(total(rs).n)} 次 · ${compact(total(rs).tokens)} Token`,costText(total(rs)))).join("")+
      a.row("全部请求明细","go","model-requests","file-text")+a.note("仅统计模型实际返回的 Token 用量。费用按单价估算，实际扣费以服务商账单为准。");
  };
  actions["md-period"]=(a,v)=>{if(v==="自定"){a.go("model-filter","custom");return;}filters.period=v;a.refresh();};
  actions["md-group"]=(a,v)=>{filters.group=v;a.refresh();};
  actions["md-session-usage"]=a=>{filters={period:"全部",group:"厂家",cid:"",model:"",thread:a.current().id,from:"",through:""};a.go("usage");};
  actions["md-reset-filters"]=a=>{filters={period:"全部",group:filters.group,cid:"",model:"",thread:"",from:"",through:""};a.refresh();};
  routes["model-filter"]=(a,mode)=>{
    const rs=db(a).ledger,opts=items=>[["","全部"],...items],ids=new Map([...apiRecords(a).map(r=>[r.id,r.name]),...rs.map(e=>[e.cid,e.relay])]);
    return select(a,"mu-period","日期范围",periodOpts.map(p=>[p,p]),mode==="custom"?"自定":filters.period)+`<div class="mu-two" id="mu-dates"${mode==="custom"||filters.period==="自定"?"":" hidden"}>${input(a,"mu-from","起始日期",filters.from,'type="date"')}${input(a,"mu-through","结束日期",filters.through,'type="date"')}</div>`+
      select(a,"mu-cid","中转站",opts([...ids]),filters.cid)+select(a,"mu-filter-model","具体型号",opts([...new Set(rs.map(e=>e.model))].map(x=>[x,x])),filters.model)+
      select(a,"mu-thread","对话",opts([...new Set([...a.state.chats.map(c=>c.id),...rs.map(e=>e.thread).filter(Boolean)])].map(x=>[x,threadName(a,x)])),filters.thread)+
      a.solid("应用筛选","md-filter","","check")+statusBox;
  };
  actions["md-filter"]=a=>{const val=id=>a.$(id).value,from=val("mu-from"),through=val("mu-through"),period=val("mu-period");if(period==="自定"&&(!from&&!through||from&&through&&from>through))return status(a,"请至少填写一个日期，结束日期不可早于开始日期。");
    Object.assign(filters,{from,through,period,cid:val("mu-cid"),model:val("mu-filter-model"),thread:val("mu-thread")});a.back();};
  routes["model-requests"]=(a,v)=>{
    let rs=filtered(a);if(v){const [k,n]=JSON.parse(v);rs=rs.filter(e=>e[k]===n);}
    return (rs.length?a.heading(`${rs.length} 笔请求`):a.note("当前范围没有记录。"))+rs.map(e=>anchor(a,"model-usage-detail",e.id,e.model,`${e.relay} · ${e.date.slice(5)} ${e.time} · ${e.purpose}`,fee(e)==null?"待补价":money(fee(e)))).join("");
  };
  routes["model-usage-detail"]=(a,id)=>{const e=db(a).ledger.find(x=>x.id===id);if(!e)return a.note("记录不存在。");
    return a.heading(e.model)+[["中转站",e.relay],["对话",threadName(a,e.thread)],["用途",e.purpose],["时间",e.date+" "+e.time],["全部输入",format(e.input)],["其中缓存读取 / 写入",`${format(e.cached)} / ${format(e.written)}`],["输出",format(e.output)],["计价依据",e.reestimate?.source||e.source],["参考金额",fee(e)==null?"待补价":money(fee(e))]].map(([k,v])=>summary(a,k,v)).join("")+a.row("价格管理","go","model-rates","");
  };
  const shownRate=v=>v==null?"—":`¥${+Number(v).toFixed(5)}`;
  routes["model-rates"]=a=>{
    const id=selection(a).r,r=conn(a,id),m=selection(a).m,pr=r?effectiveRates(a,r,m):null;
    return a.heading("人民币参考价")+summary(a,"内置模型",`${Object.keys(PRICES).length} 个 · sub2api 快照`)+summary(a,"价格 / 汇率日期","2026-11-07 / 2026-10-30")+summary(a,"换算",`1 USD = ${FX.toFixed(4)} CNY`)+
      (pr?a.heading(m)+summary(a,"当前来源",pr.source)+summary(a,"输入 / 输出 · 每百万 Token",pr.unit?`${shownRate(pr.unit[0])} / ${shownRate(pr.unit[1])}`:"待补价"):"")+
      a.row("浏览参考目录","go","model-catalog","file-text")+
      a.row("导入价格表","go","model-import","file-text","sub2api / LiteLLM 格式",`${Object.keys(db(a).imported).length} 已导入`)+
      a.row("设置中转站单价","go","model-override","",`可按型号细分`,`${Object.keys(db(a).priceOverrides).length} 条`)+
      a.row("补估缺价的历史记录","md-reestimate","","refresh-cw")+a.note("新单价用于后续请求。补估保留原始记录，并单独注明价格来源。")+statusBox;
  };
  Object.assign(titles,{"model-catalog":"参考价格目录","model-merchant":"中转站公开价","model-price-detail":"型号价格"});
  function catalogRows(a,q=""){const ids=[...new Set([...Object.keys(PRICES),...Object.keys(db(a).imported)])].filter(k=>k.toLowerCase().includes(q.trim().toLowerCase()));
    return (ids.length?a.note(`匹配 ${ids.length} 个${ids.length>30?" · 显示前 30 个":""}`):a.note("没有匹配的参考价。"))+ids.slice(0,30).map(id=>anchor(a,"model-price-detail",id,id,"输入 / 输出 · 每百万 Token",((db(a).imported[id]||PRICES[id]).slice(0,2).map(n=>shownRate(n*FX))).join(" / "))).join("");}
  routes["model-catalog"]=a=>input(a,"mu-price-search","搜索型号","","type=\"search\" placeholder=\"输入型号 ID\"")+`<div id="mu-price-results">${catalogRows(a)}</div>`+a.row("检查默认目录","md-catalog-refresh","","refresh-cw")+statusBox;
  routes["model-price-detail"]=(a,id)=>{const rate=db(a).imported[id]||PRICES[id];if(!rate)return "";return a.heading(id)+summary(a,"来源",db(a).imported[id]?"导入的参考价":"内置 sub2api 快照")+["输入","输出","缓存读取","缓存写入"].map((n,i)=>summary(a,n,rate[i]==null?"未单列，估算按普通输入":`${shownRate(rate[i]*FX)} · $${+rate[i].toFixed(6)} / 百万`)).join("")+summary(a,"参考汇率",`美元 × ${FX.toFixed(4)}`);};
  actions["md-catalog-refresh"]=a=>status(a,`本地目录检查完成，共 ${Object.keys(PRICES).length} 个可计价型号。`);
  routes["model-merchant"]=a=>a.note("可从服务商获取价格表，在这里导入或手动填写单价。")+a.goRow("导入价格表","model-import","file-text")+a.goRow("手动单价","model-override","pencil");
  function parseReference(all){
    if(all===null||typeof all!=="object"||Array.isArray(all)||Object.keys(all).length>25000)throw Error();
    const parsed=Object.create(null);
    for(const [id,item] of Object.entries(all)){
      if(["__proto__","constructor","prototype","sample_spec"].includes(id)||!id.trim()||id.length>250||typeof item!=="object"||!item)continue;
      const numbers=[item.input_cost_per_token,item.output_cost_per_token,item.cache_read_input_token_cost,item.cache_creation_input_token_cost];
      if(numbers.slice(0,2).some(n=>typeof n!=="number"||!Number.isFinite(n)||n<0)||numbers.slice(2).some(n=>n!=null&&(typeof n!=="number"||!Number.isFinite(n)||n<0)))continue;
      parsed[id]=numbers.map(n=>n==null?null:n*1e6); 
    }if(!Object.keys(parsed).length)throw Error();return parsed;
  }
  routes["model-import"]=a=>a.heading("价格表 JSON")+`<label class="mu-field">选择本地文件<input type="file" id="mu-price-file" accept=".json,application/json"></label><label class="mu-field">或粘贴价格内容<textarea id="mu-json" rows="5" spellcheck="false" placeholder="按型号填写每 Token 美元单价"></textarea></label>`+
    a.solid("导入并应用","md-import","","check")+statusBox;
  actions["md-import"]=a=>{try{const text=a.$("mu-json").value;if(text.length>4e6)throw Error();const table=parseReference(JSON.parse(text));Object.assign(db(a).imported,table);a.persist();a.back();a.toast(`已导入 ${Object.keys(table).length} 条单价`);}catch{status(a,"未找到有效的美元单价；请检查 JSON 与输入、输出字段（最多 4 MB）。");}};
  function overrideInputs(a,key){
    const [rid,model]=key?JSON.parse(key):[selection(a).r,""];const r=conn(a,rid)||apiRecords(a)[0];if(!r)return a.note("请先添加连接。");const current=db(a).priceOverrides[`${r.id}|${model}`]?.rates;
    return select(a,"mu-rate-cid","中转站",apiRecords(a).map(r=>[r.id,r.name]),r.id)+input(a,"mu-rate-model","具体型号（留空应用到整站）",model,'placeholder="例如 gpt-5" maxlength="220"')+
      select(a,"mu-currency","每百万 Token · 币种",[["CNY","人民币 CNY"],["USD","美元 USD"]],"CNY")+
      `<div class="mu-two">${["输入","输出","缓存读取","缓存写入"].map((s,i)=>input(a,`mu-rate-${i}`,s,current?.[i]??"",`type="number" min="0" step="any" placeholder="${i<2?"必填":"同输入"}"`)).join("")}</div>`+a.solid("保存单价","md-rate-save","","check")+
      (key?a.row("移除此单价","md-rate-remove",key,"x"):"")+statusBox;
  }
  routes["model-override"]=(a,key)=>overrideInputs(a,key)+(!key?Object.entries(db(a).priceOverrides).map(([k,o])=>{const at=k.indexOf("|"),r=k.slice(0,at),m=k.slice(at+1);return anchor(a,"model-override",JSON.stringify([r,m]),conn(a,r)?.name||"已移除连接",m||"整站默认",`${shownRate(o.rates[0])} 输入`);}).join(""):"");
  actions["md-rate-save"]=a=>{
    const v=id=>a.$(id).value.trim(),r=conn(a,v("mu-rate-cid")),m=v("mu-rate-model"),values=Array.from({length:4},(_,i)=>v(`mu-rate-${i}`));
    if(!r||m.includes("|")||values.slice(0,2).some(n=>!n)||values.some(n=>n&&(!Number.isFinite(Number(n))||+n<0)))return status(a,"输入、输出须为非负单价。");
    const factor=v("mu-currency")==="USD"?FX:1;db(a).priceOverrides[`${r.id}|${m}`]={rates:values.map(x=>Number(x||values[0])*factor)};a.refresh();status(a,"已保存，新的请求使用此单价。");
  };
  actions["md-rate-remove"]=(a,v)=>{const [r,m]=JSON.parse(v);delete db(a).priceOverrides[`${r}|${m}`];a.persist();a.back();a.toast("已移除单价");};
  actions["md-reestimate"]=a=>{let changed=0;for(const e of db(a).ledger){if(fee(e)!=null)continue;const r=conn(a,e.cid)||{id:e.cid};const {unit,source}=effectiveRates(a,r,e.model);if(!unit)continue;e.reestimate={cost:((e.input-e.cached-e.written)*unit[0]+e.output*unit[1]+e.cached*unit[2]+e.written*unit[3])/1e6,source:`后续补估 · ${source}`};changed++;}a.composer();a.refresh();status(a,changed?`已补估 ${changed} 笔。`:"没有可补估的记录。");};
  document.addEventListener("input",event=>{
    const el=event.target;if(el.id==="mu-find-model"){const needle=el.value.trim().toLowerCase();let any=false;for(const row of document.querySelectorAll(".mu-model")){row.hidden=!row.dataset.muFind.includes(needle);if(!row.hidden)any=true;}document.getElementById("mu-model-empty").hidden=any;}
    if(el.id==="mu-effort"){const i=+el.value,max=+el.max,name=JSON.parse(el.dataset.labels)[i];document.getElementById("mu-effort-name").textContent=name;el.setAttribute("aria-valuetext",name);const stage=document.querySelector(".mu-effort-stage");if(stage){stage.dataset.peak=String(i===max);stage.querySelector("img").src=effortFrame(stage.dataset.role,i,max);stage.style.setProperty("--mu-speed",`${1.9-i/max}s`);stage.style.setProperty("--mu-tilt",`${1+i*.9}deg`);}}
    if(el.id==="mu-period"){const range=document.getElementById("mu-dates");if(range)range.hidden=el.value!=="自定";}
    if(el.id==="mu-price-search"&&currentApi)document.getElementById("mu-price-results").innerHTML=catalogRows(currentApi,el.value);
  });
  document.addEventListener("change",async event=>{if(event.target.id!=="mu-price-file")return;const f=event.target.files[0],out=document.getElementById("mu-json"),feedback=document.getElementById("mu-status");if(!f||!out)return;if(f.size>4e6){feedback.textContent="文件超过 4 MB。";return;}try{out.value=await f.text();feedback.textContent=`已载入 ${f.name}`;}catch{feedback.textContent="无法读取文件。";}});
  let currentApi;
  (window.pdModules=window.pdModules||[]).push({titles,routes,actions,init(a){currentApi=a;init(a);},sync,composer:composeStrip,beforeSend});
})();
