<div align="center">
  <img src="docs/assets/hero-banner.png" alt="胖嘟 Pangdu — 跨设备 AI 总指挥 &amp; 原生 60FPS 双向远控引擎" width="100%" />

  <br/><br/>

  [![License](https://img.shields.io/badge/协议-GPL--3.0_%2B_商业双许可-5243E8?style=flat-square)](LICENSE)
  [![Platforms](https://img.shields.io/badge/平台-Android_|_Windows_|_macOS_|_iOS_|_Linux-0284C7?style=flat-square)](https://github.com/gaochiyifeng/pangdu/releases)
  [![Security](https://img.shields.io/badge/加密-X25519_%2B_AES--256--GCM-16A34A?style=flat-square)](docs/ARCHITECTURE_AND_SECURITY.md)

  [English](README.md) · **简体中文** · [发行版下载](https://github.com/gaochiyifeng/pangdu/releases) · [编译指南](docs/MULTI_PLATFORM_BUILD.md) · [协议规范](stream-engine/PROTOCOL.md)
</div>

---

**胖嘟（Pangdu）** 是一款支持自建部署的 **跨设备 AI 工作台** 与 **纯自研 60FPS 原生双向远控引擎**（`PangduStream v1`，零 AGPL 依赖）。

## 核心功能

- **60FPS 原生双向远控** — 覆盖 Windows、macOS、Android 与 iOS 硬件编解码，支持手机控电脑与免 Root 电脑控手机。
- **弱网直连与加密中继** — 内置局域网 / IPv6 / UPnP / 128 路纯 IPv4 打洞，自动兜底 X25519 + AES-256-GCM 端到端加密盲中继。
- **多模型 AI 与 CLI 总指挥** — 支持 BYOK 多模型对话、安卓端侧自动执行，以及手机远程并发指挥多台电脑上的 Claude Code / Codex / Gemini CLI。
- **安全可自建** — `server/install.sh` 一键部署 3 MB 单文件服务端，可选登录强制鉴权中继，全端采用 Keystore / DPAPI / 钥匙串保护凭据。

## 支持平台

| 平台 | 技术栈 | 产物格式 |
| :--- | :--- | :--- |
| **Android** | Kotlin Compose · MediaCodec 60FPS | ARM64 `.apk` |
| **Windows** | C# (.NET 4.8) · C++17 DXGI/MF · Go | 便携 `.zip` |
| **macOS** | Swift ScreenCaptureKit · VideoToolbox · Go | `.dmg` / `.zip` |
| **iOS / iPadOS** | SwiftUI · VideoToolbox · Metal · CryptoKit | 未签名 `.ipa` |
| **Linux 服务端** | 纯 Go 标准库 · 可选 FastAPI 门户 | 静态二进制 / Docker |

## 快速上手

**局域网 / IPv6 直连（无需服务器）**
1. 前往 [Releases](https://github.com/gaochiyifeng/pangdu/releases) 下载对应桌面端与移动端安装包。
2. 运行 `pangdu-link.exe`（Windows）或 `PangduStream.app`（macOS），手机扫码即可直连。

**一键自建中继服务器（30 秒）**
```bash
cd server && chmod +x install.sh
./install.sh --name="My-Node" --region="SELF" --domain="relay.example.com"
```

## 开源许可

采用 **[GNU GPL-3.0](LICENSE) + 胖嘟商业双许可**：个人使用与开源二次开发免费遵循 GPL-3.0，企业闭源商用或 OEM 集成须获取商业授权（品牌与专属形象详见 [NOTICE](NOTICE)）。
