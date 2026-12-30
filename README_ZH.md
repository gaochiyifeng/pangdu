<div align="center">
  <img src="desktop-windows/pangdu-dog.png" alt="胖嘟 Pangdu" width="112" />
  <h1>胖嘟 Pangdu</h1>
  <p>跨平台 60FPS 双向远程桌面、手机远程操控电脑 AI CLI 与多模型 AI 工作台。</p>

  [English](README.md) · **简体中文** · [发行版下载](https://github.com/gaochiyifeng/pangdu/releases) · [协议规范](stream-engine/PROTOCOL.md) · [全平台编译指南](docs/MULTI_PLATFORM_BUILD.md) · [架构与安全](docs/ARCHITECTURE_AND_SECURITY.md)
</div>

---

**胖嘟（Pangdu）** 将手机端多模型 AI 对话、安卓端侧自动执行、多台电脑 AI CLI 远程操控与硬件加速双向远程桌面（`PangduStream v1`）整合为一套支持自建部署的跨设备工具。

## 系统架构

```mermaid
flowchart LR
    Phone["Android / iOS 客户端<br/>远控视图 · AI 对话 · CLI 操控"]
    PC["Windows / macOS 电脑端<br/>画面采集 · 键鼠输入 · 本机 AI CLI"]
    Server["可选自建信令与中继服务端<br/>TCP :21126/:21127 · UDP :21126/:21129"]
    Portal["可选账号与设备发现门户<br/>邮箱鉴权 · 中继票据 · 在线设备列表"]

    Phone <-->|"局域网 / IPv6 / UDP 打洞直连（端到端加密）"| PC
    Phone <-->|"加密 UDP/TCP 中继兜底"| Server
    PC <-->|"加密 UDP/TCP 中继兜底"| Server
    Phone -.->|"短时票据与在线电脑列表"| Portal
    PC -.->|"短时票据与在线心跳"| Portal
```

## 核心功能

### 双向远程桌面
- **手机控电脑（60FPS）**：覆盖 Windows（DXGI + Media Foundation）、macOS（ScreenCaptureKit + VideoToolbox）、Android（MediaCodec）与 iOS/iPadOS（VideoToolbox + Metal）硬件编解码，支持系统音频、剪贴板同步、多屏切换、缩放放大镜与完整虚拟键盘。
- **电脑控电脑（60FPS）**：内置 Windows 原生图形播放器（Media Foundation H.264 硬解 + WASAPI 立体声音频），可直接连接远程 Windows 或 macOS 主机，支持键鼠、中文输入法、剪贴板同步、画质与多屏切换。
- **电脑控手机（免 Root）**：在 Windows 桌面直接查看并操控已配对的安卓手机（MediaProjection + 无障碍兜底），支持鼠标点击、拖拽、滚轮与键盘输入。

### 网络穿透与安全
- **直连优先、中继兜底**：支持局域网、公网 IPv6、Tailscale/Headscale 组网、UPnP/NAT-PMP 端口映射与 UDP 打洞，无法直连时自动切换加密 UDP/TCP 中继。
- **端到端加密**：双端直接协商会话密钥（X25519 + HKDF-SHA256 + AES-256-GCM），中继服务器仅转发密文。
- **VPN / 代理共存**：Windows 端主动绑定物理网卡发起局域网探测与直连，减少与本机 VPN / TUN 虚拟网卡的冲突。
- **本地凭据保护**：分别通过 Android Keystore、Windows DPAPI 与 macOS 钥匙串保护令牌与访问密码，新装生成独立随机密码，默认启用保守审批权限。

### AI 工作台与远程 CLI
- **多模型对话**：自带 API Key（支持 Claude、Gemini、GPT 及 OpenAI 兼容接口），可在同一会话内切换模型、调整推理强度并统计用量。
- **工作空间与端侧执行**：支持 HTML、Mermaid、表格、JSON 与代码产物预览，以及安卓端侧任务执行。
- **多电脑 AI CLI 操控**：从手机远程启动并查看多台电脑上的 Claude Code、Codex 与 Gemini CLI 会话，支持内联审批确认及一键切换远程桌面。

### 可选自建门户
- **登录鉴权中继**：可开启短时 HMAC 中继票据（`pdt1`），仅允许已登录账号使用自建中继，附带按 IP 限流与设备码防抢占保护。
- **同账号设备发现**：桌面端登录账号后定时上报在线状态，手机登录同一账号即可自动发现名下在线电脑，服务端不保存桌面访问密码。

## 支持平台

| 平台 | 技术栈 | 产物格式 | 构建流水线 |
| :--- | :--- | :--- | :--- |
| **Android** | Kotlin · Jetpack Compose · MediaCodec | ARM64 `.apk` | [release.yml](.github/workflows/release.yml) |
| **Windows** | C# (.NET 4.8) · C++17 (DXGI/MF) · Go | 便携 `.zip` | [release.yml](.github/workflows/release.yml) |
| **macOS** | Swift (ScreenCaptureKit/VideoToolbox) · Go | `.dmg` / `.zip`（`arm64` / `x86_64`） | [apple-build.yml](.github/workflows/apple-build.yml) |
| **iOS / iPadOS** | SwiftUI · VideoToolbox · Metal · CryptoKit | 未签名 `.ipa` | [apple-build.yml](.github/workflows/apple-build.yml) |
| **Linux 服务端** | Go · 可选 FastAPI 门户 · Docker | 静态二进制（`amd64` / `arm64`） | [release.yml](.github/workflows/release.yml) |

## 快速开始

### 1. 局域网 / IPv6 直连（无需服务器）
1. 前往 [Releases](https://github.com/gaochiyifeng/pangdu/releases) 下载对应电脑端与手机端安装包。
2. Windows 解压后运行 `pangdu-link.exe`（保持同级 `.runtime/stream/` 目录完整），macOS 打开 `PangduStream.app`。
3. 在手机端扫描二维码或输入设备码与访问密码即可连接。

### 2. 自建中继服务器
在任意 Linux VPS（1 核 1G 内存即可）上运行：

```bash
cd server
chmod +x install.sh
./install.sh --name="My-Node" --region="SELF" --domain="relay.example.com"
```

脚本会自动启动 `pangdu-stream-server`（TCP `21126/21127`、UDP `21126/21129`）、`pangdu-relay` 与 Caddy HTTPS，并打印一键导入链接 `pangdu://setup?...` 与二维码。

如需同时部署可选账号门户与登录鉴权中继：

```bash
./install.sh --with-portal --name="My-Node" --domain="portal.example.com"
docker exec -it pangdu-portal python3 -m pangdu_portal.admin_cli create-admin --email admin@example.com
```

## 从源码编译

```bash
# Go 网络内核与服务端测试
cd stream-engine/net-engine && go test ./...

# Android ARM64 安装包
cd android && ./gradlew :app:assembleBetaRelease -Ppangdu.openSource=true -Ppangdu.releaseAbi=arm64-v8a -Ppangdu.slimApk=true --no-daemon

# Windows 桌面端（PowerShell）
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\desktop-windows\build.ps1 -OpenSource
```

完整跨平台与 Apple（macOS / iOS）编译说明见 [docs/MULTI_PLATFORM_BUILD.md](docs/MULTI_PLATFORM_BUILD.md) 与 [docs/APPLE_BUILD_GUIDE.md](docs/APPLE_BUILD_GUIDE.md)。

## 目录结构

| 目录 | 说明 |
| :--- | :--- |
| `android/` | Android 客户端（AI 工作台、60FPS 远控视图、电脑控手机服务、端侧任务执行） |
| `desktop-windows/` | Windows 桌面助手（`pangdu-link.exe`）、设备配对、AI CLI 总控与电脑控手机端 |
| `stream-engine/` | `PangduStream v1` 采集端（Windows C++、macOS Swift）、iOS 端与 Go 网络/打洞内核 |
| `server/` | Linux 信令与中继服务端、可选 FastAPI 账号门户、Docker 与 `install.sh` 脚本 |
| `docs/` | 编译指南、架构与安全文档、静态介绍页 |
| `tools/` | 提交前与 CI 仓库合规扫描脚本 |

## 开源许可

采用 **[GNU GPL-3.0](LICENSE)**（个人与开源使用）与 **胖嘟商业许可**（企业闭源商用或 OEM 集成）双许可协议。品牌名称与美术资源保留详见 [NOTICE](NOTICE)，第三方运行库声明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
