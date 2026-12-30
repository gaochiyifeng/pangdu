(() => {
  "use strict";
  const legacy = location.pathname.startsWith("/pangdu/");
  const updates = legacy ? "/pangdu-updates/" : "/updates/stable/";
  const feed = updates + "latest.json";
  const fromFile = location.protocol === "file:";
  const systemNames = {31:"12", 32:"12L", 33:"13", 34:"14", 35:"15", 36:"16"};
  let pending;

  function unpack(data) {
    const invalid = () => new Error("发布清单信息不完整，暂时无法提供安装包。");
    if (!data || data.packageName !== "cn.pocket.assistant" ||
        typeof data.versionName !== "string" || !/^\d+(?:\.\d+)+(?:[-+][\w.-]+)?$/.test(data.versionName) ||
        !Number.isSafeInteger(data.versionCode) || data.versionCode < 1 ||
        !Number.isSafeInteger(data.minSdk) || data.minSdk < 1 ||
        !Number.isSafeInteger(data.sizeBytes) || data.sizeBytes < 1 ||
        typeof data.sha256 !== "string" || !/^[a-f0-9]{64}$/i.test(data.sha256) ||
        typeof data.apkUrl !== "string") throw invalid();
    let url;
    try { url = new URL(data.apkUrl); } catch { throw invalid(); }
    if (url.origin !== location.origin || url.protocol !== "https:" || url.username || url.password ||
        url.search || url.hash || url.pathname !== updates+"apks/pangdu-"+data.versionName.replaceAll("+","_")+"-"+data.versionCode+"-"+data.sha256.slice(0,12)+".apk") throw invalid();
    if (!legacy && (data.schemaVersion!==2 || data.channel!=="stable" || data.expiresAt*1000 <= Date.now())) throw invalid();
    const sdk = systemNames[data.minSdk];
    return {
      version: data.versionName,
      size: `${(data.sizeBytes / 1048576).toFixed(1)} MiB`,
      system: sdk ? `Android ${sdk} 及以上` : `Android API ${data.minSdk} 及以上`,
      url: 'api/v1/download/latest?sha256='+data.sha256,
      notes:data.notes,
      hash: data.sha256.toLowerCase()
    };
  }

  async function load() {
    if (fromFile) throw new Error("本机预览无法检查发布版本，请到官网获取安装包。");
    if (!pending) {
      pending = (async () => {
        let data, paused=false;
        try {
          const response = await fetch(feed, {cache:"no-store", redirect:"error", credentials:"omit", signal:AbortSignal.timeout(8000)});
          if (!response.ok) {
            if (!legacy && response.status===503) paused=(await response.json())?.error?.code==='release_paused';
            throw new Error();
          }
          data = await response.json();
        } catch { throw new Error(paused?"Android 正式版已暂停下载，请稍后再试。":"暂时读不到发布清单，请重新检查。"); }
        return unpack(data);
      })().finally(() => { pending = undefined; });
    }
    return pending;
  }

  async function display(root) {
    const find = name => root.querySelector(`[data-release="${name}"]`);
    const status = find("status"), info = find("info"), link = find("link");
    const retry = find("retry");
    if (root.getAttribute("aria-busy") === "true") return;
    root.setAttribute("aria-busy", "true");
    info.hidden = link.hidden = retry.hidden = true;
    link.removeAttribute("href");
    status.textContent = "正在检查发布版本…";
    try {
      const release = await load();
      for (const field of ["version","size","system","hash","notes"]) find(field).textContent = release[field];
      link.href = release.url;
      link.hidden = info.hidden = false;
      status.textContent = legacy ? "旧版兼容通道" : "当前发布版本";
    } catch (error) {
      status.textContent = error.message;
      retry.hidden = fromFile;

    } finally {
      root.setAttribute("aria-busy", "false");
    }
  }


  const windows = document.getElementById("windows");
  async function checkWindows(){
    if(!windows || legacy || fromFile || windows.getAttribute("aria-busy")==="true") return;
    const status=document.getElementById("windows-status"), meta=document.getElementById("windows-meta");
    const link=document.getElementById("windows-download"), retry=document.getElementById("windows-check");
    windows.setAttribute("aria-busy","true");
    link.hidden=meta.hidden=retry.hidden=true;
    link.removeAttribute("href");
    status.textContent="正在检查 Windows 发布版本…";
    try {
      const reply=await fetch("/updates/windows/latest.json",{redirect:"error",credentials:"omit",cache:"no-store",signal:AbortSignal.timeout(8000)});
      if(!reply.ok) throw new Error();
      const data=await reply.json();
      const now=Math.floor(Date.now()/1000);
      if(data.schemaVersion!==1 || data.product!=="pangdu-link" || data.channel!=="windows" ||
        !Number.isInteger(data.versionCode) || data.versionCode<14 || data.versionCode>2100000000 ||
        typeof data.versionName!=="string" || !/^[0-9]+\.[0-9]+$/.test(data.versionName) || data.versionName.length>32 ||
        typeof data.sha256!=="string" || !/^[a-f0-9]{64}$/.test(data.sha256) ||
        !Number.isInteger(data.sizeBytes) || data.sizeBytes<1 || data.sizeBytes>104857600 ||
        !Number.isSafeInteger(data.issuedAt) || !Number.isSafeInteger(data.expiresAt) ||
        data.issuedAt<=0 || data.issuedAt>now+300 || now>=data.expiresAt || data.issuedAt>=data.expiresAt ||
        data.expiresAt-data.issuedAt>31*86400 || typeof data.notes!=="string" || !data.notes.trim() || data.notes.length>4000 ||
        typeof data.keyId!=="string" || !/^[a-zA-Z0-9_-]{1,64}$/.test(data.keyId) ||
        typeof data.signature!=="string" || !/^[a-zA-Z0-9+/]{510,}={0,2}$/.test(data.signature) ||
        location.protocol!=="https:" || data.url!==location.origin+"/updates/windows/files/pangdu-link-"+data.versionName+"-"+data.sha256.slice(0,12)+".zip") throw new Error();
      document.getElementById("windows-notes").textContent=data.notes;
      document.getElementById("windows-hash").textContent=data.sha256;
      status.textContent="Windows "+data.versionName+" · "+(data.sizeBytes/1048576).toFixed(1)+" MiB";
      link.href=data.url;
      link.hidden=meta.hidden=false;
    } catch {
      status.textContent="暂无可验证的公开下载。内测用户可继续手动添加电脑。";
      retry.hidden=false;
    } finally {
      windows.setAttribute("aria-busy","false");
    }
  }
  if(windows){
    document.getElementById("windows-check").addEventListener("click",checkWindows);
    if(legacy) document.getElementById("windows-status").textContent="旧版兼容通道只提供 Android 下载。";
    else if(fromFile) document.getElementById("windows-status").textContent="本地预览无法检查 Windows 发布版本。";
    else checkWindows();
  }
  window.pangduRelease = {load};
  for (const root of document.querySelectorAll("[data-release-panel]")) {
    root.querySelector('[data-release="retry"]').addEventListener("click", () => display(root));
    if (root.dataset.releasePanel === "page") display(root);
  }
})();
