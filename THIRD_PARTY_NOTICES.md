# 胖嘟（Pangdu）— 自主版权与第三方基础运行库声明

## 一、胖嘟 100% 自主研发核心（GNU GPL-3.0 + 胖嘟商业双许可）

**Copyright (c) 2026 胖嘟 (Pangdu). All rights reserved.**

以下全部核心程序、协议与引擎均为 **胖嘟团队独立自主研发**：

| 胖嘟自研模块 | 技术栈 | 许可与归属 |
| --- | --- | --- |
| **PangduStream v1 (`PDS1`) 60FPS 远程桌面协议与引擎** | Windows C++17 (DXGI / Media Foundation / WASAPI / Win32 SendInput) | Copyright © 2026 胖嘟 (Pangdu) · GPL-3.0 + 商业双许可（零第三方 DLL） |
| **PangduStream v1 网络、E2EE 与自建服务端 (`net-engine`)** | Go 1.26 标准库（X25519 / HKDF-SHA256 / AES-256-GCM / IPv6 双向打洞 / IPv4 反向交叉与多套接字生日悖论打洞 / PDUR UDP 盲转 + XOR-FEC） | Copyright © 2026 胖嘟 (Pangdu) · GPL-3.0 + 商业双许可（零外部依赖） |
| **Android 60FPS 原生硬解视图 (`stream/`)** | 纯 Kotlin + Android `MediaCodec` / `TextureView` / `AudioTrack` + 预打洞热池 (`WarmPunchPool`) | Copyright © 2026 胖嘟 (Pangdu) · GPL-3.0 + 商业双许可 |
| **macOS & iOS 原生远控引擎 (`mac-capture` / `ios-viewer`)** | 纯 Swift (`ScreenCaptureKit` / `VideoToolbox` / `Metal` / `CryptoKit`) | Copyright © 2026 胖嘟 (Pangdu) · GPL-3.0 + 商业双许可 |
| **胖嘟跨设备 AI 工作台、多电脑 AI 总指挥与管理员内测发放系统** | Kotlin Compose / C# .NET 4.8 / Python FastAPI | Copyright © 2026 胖嘟 (Pangdu) · GPL-3.0 + 商业双许可 |

> **品牌与美术保留**：开源许可仅涵盖源代码，不授予“胖嘟 / Pangdu”名称、官方 Logo 与角色立绘的商标使用权；二次分发须更换独立名称与图标。

---

## 二、编译期实际引用的基础第三方开源运行库

为确保完全合规，下表仅列出各端构建打包过程中**实际编译依赖**的常规开源基础库，其原始版权归各自原作者所有：

| 基础开源库 | 版本 / 用途 | 许可证与来源 |
| --- | --- | --- |
| AndroidX / Jetpack Compose / Kotlin / Coroutines | Compose BOM 2025.02.00、协程 1.10.2、WorkManager 2.10.0、DocumentFile 1.0.1 | Apache-2.0 |
| OkHttp / Okio | 4.12.0；基础 HTTP 网络请求 | Apache-2.0；https://github.com/square/okhttp |
| Markwon / commonmark-java | 4.6.2 / 0.13.0；Markdown 排版 | Apache-2.0 / BSD-2-Clause；见 [MARKDOWN_NOTICES.md](android/app/src/main/assets/licenses/MARKDOWN_NOTICES.md) |
| ZXing Core | 3.5.3；二维码矩阵绘制 | Apache-2.0；https://github.com/zxing/zxing |
| QRCoder | 1.6.0；Windows 端本地二维码绘制 | MIT；https://github.com/codebude/QRCoder |
| Mika Control Core | v0.1.38；可选安卓无 Root 后台执行运行时 | Apache-2.0；详见 [MIKA_CONTROL_SOURCES.md](android/app/src/main/assets/licenses/MIKA_CONTROL_SOURCES.md) |
| SPAKE2 | 2.2.1；可选无线调试配对协议库 | LGPL-3.0；源码与重链接说明见 [SPAKE2-RELINK.md](android/app/src/main/assets/licenses/SPAKE2-RELINK.md) |
| LibADB / libsu / Shizuku API / Conscrypt / Bouncy Castle | 可选增强执行与 TLS 基础库 | Apache-2.0 / BSD / MIT；详见 [ENHANCED-NOTICES.md](android/app/src/main/assets/licenses/ENHANCED-NOTICES.md) |
| Vosk Android / JNA | 0.3.75 / 5.18.1；可选本机离线语音识别 | Apache-2.0；https://github.com/alphacep/vosk-api |
| JSch (mwiede) | 0.2.26；可选 SSH 客户端基础库 | [Revised BSD](android/app/src/main/assets/licenses/JSch-0.2.26-LICENSE.txt) · [JZlib](android/app/src/main/assets/licenses/JSch-0.2.26-LICENSE.JZlib.txt) · [jBCrypt](android/app/src/main/assets/licenses/JSch-0.2.26-LICENSE.jBCrypt.txt) |
| Three.js | r160；可选自备 3D 桌宠模型渲染 | MIT；原始许可保留于 `android/app/src/main/assets/pet3d/vendor/THREE-LICENSE.txt` |
| SmartIR / python-broadlink | 可选家电红外码与协议参考 | MIT；原文见 `SmartIR-LICENSE.txt`、`python-broadlink-LICENSE.txt` |
| KangWang42/remote-ai | 354cfaae；Windows 虚拟网卡过滤启发式参考 | MIT；https://github.com/KangWang42/remote-ai |
| model-price-repo | 2026-11-07 公开模型参考价快照 | MIT；原文见 `model-price-repo-LICENSE.txt` |
| 微信适配参考 | Mika / openclaw-weixin 协议参考 | Apache-2.0 / MIT；详见 [WEIXIN_SOURCES.md](android/app/src/main/assets/licenses/WEIXIN_SOURCES.md) |