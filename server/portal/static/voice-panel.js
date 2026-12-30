(() => {
  "use strict";

  function voicePanel(a) {
    const { assistant, personal, model, provider, chatRead } = a.state;
    const selected = model && model !== "选择型号" && provider !== "模型库";
    const canListen = !!(window.SpeechRecognition || window.webkitSpeechRecognition);
    const canSpeak = !!(window.speechSynthesis && window.SpeechSynthesisUtterance);
    const voice = personal.voice || "系统默认";
    const modelRow = selected
      ? a.goRow("当前模型", "models", "layers", model)
      : a.goRow("连接模型", "connections", "layers", "转写后可随时连接模型再发送");

    return `<div class="voice-panel">
      <div class="voice-intro">
        <span class="voice-orb" aria-hidden="true">${a.ico("audio-lines",38)}</span>
        <h3>和${a.esc(assistant)}说说</h3>
        ${canListen ? a.note("说完后可编辑文字，再发送给助手。") +
          a.solid("语音输入","go","dictation","mic") :
          a.note("此浏览器不支持语音识别。") + a.solid("返回打字","p-open-chat","","message-square")}
      </div>
      <div class="voice-options">
        ${modelRow}
        ${canSpeak ? a.goRow("音色与语速", "voice-sound", "volume-2", `${voice} · ${personal.rate} 倍`) +
          a.switchRow("自动朗读回复", "p-root", "chatRead", !!chatRead) +
          a.row("停止播报", "p-speech-stop", "", "square", "", "", "") :
          a.note("此浏览器不支持系统朗读。")}
      </div>
      <a class="voice-android" href="download.html">
        ${a.ico("smartphone",17)}<span>在 Android 版使用连续语音通话</span>${a.ico("arrow-up-right",16)}
      </a>
    </div>`;
  }

  (window.pdModules ||= []).push({
    routes: { "voice-call": voicePanel },
    titles: { "voice-call": "语音对话" }
  });
})();
