# 胖嘟 Apple 全平台指南（macOS 桌面被控端 + iOS / iPadOS 60FPS 远控端）

> **100% 原生 Apple 框架 · 零 Flutter · 零 AGPL 依赖**
> 完整兼容 `PangduStream v1 (PDS1 + PDU1)` 协议，可与 Windows 电脑端、Android 手机端以及自建 `pangdu-stream-server` 跨平台无缝互通（如 **iPhone 控 Windows / Mac**、**Android 控 Mac**）。

---

## 一、架构与原生技术栈

| 平台 | 代码目录 | 原生底层技术 | 产物 |
| :--- | :--- | :--- | :--- |
| **macOS 被控端**（M1~M4 & Intel，macOS 13+） | `stream-engine/mac-capture/` + `stream-engine/net-engine/` | `ScreenCaptureKit` 60FPS 抓屏与系统音频 + `VideoToolbox` 硬件 H.264 + `CoreGraphics CGEvent` 键鼠/中文输入 + `NSPasteboard` 剪贴板 + Go `pangdu-stream-host` | `PangduStream.app` / `.dmg` / `.zip`（仅 ~4 MB） |
| **iOS / iPadOS 远控端**（iOS 16+） | `stream-engine/ios-viewer/` | `SwiftUI` + `CryptoKit` (X25519 / HKDF-SHA256 / AES-256-GCM / HMAC) + `AVSampleBufferDisplayLayer` 硬件零拷贝 60FPS 解码 + `AVAudioEngine` 立体声 ADPCM + `50%~400%` 零偏移缩放与铺满无黑边 | `PangduStream-iOS-0.014-unsigned.ipa`（仅 ~2 MB） |

---

## 二、如何一键拿到 `.dmg` 和 `.ipa`（无需自己买 Mac！）

### 方式 A：GitHub Actions 免费云端 Mac 自动编译（推荐，Windows 上直接出包）
1. 将 [pangdu-opensource](../) 推送到你的 GitHub 仓库（公开仓库 `macos-14` runner 完全免费）；
2. 在 GitHub 页面点击 **Actions → `Apple Native Build (macOS .dmg/.zip & iOS .ipa)` → Run workflow**（或推送 `v0.014` 标签自动触发）；
3. 约 **3 分钟**后在 Workflow Artifacts 里直接下载：
   - `pangdu-macos-arm64`（M 系列 Mac 专用 `.dmg` / `.zip`）
   - `pangdu-macos-x86_64`（Intel Mac 专用 `.dmg` / `.zip`）
   - `pangdu-ios-ipa`（`PangduStream-iOS-0.014-unsigned.ipa`）

### 方式 B：在 Mac 本机一行命令编译
- **编译 macOS 被控端**：
  ```bash
  chmod +x stream-engine/mac-capture/build_mac.sh
  ./stream-engine/mac-capture/build_mac.sh arm64   # Intel Mac 改为 x86_64
  ```
- **运行 Swift 协议与加密单测**：
  ```bash
  cd stream-engine/ios-viewer && swift test -v
  ```
- **用 Xcode 打开并真机安装 iOS App**：
  ```bash
  cd stream-engine/ios-viewer
  brew install xcodegen && xcodegen generate
  open PangduStreamIOS.xcodeproj
  ```
  在 Xcode 的 **Signing & Capabilities** 选择你自己的 Apple ID（免费个人账号即可安装到自己的 iPhone / iPad），插线点 Run 即可！

---

## 三、安装与首次权限说明

1. **iPhone / iPad 安装 `.ipa`**：
   - 有免费个人 Apple ID：用 **AltStore / SideStore / Sideloadly** 或 Xcode 直接签名装入 iPhone/iPad（7 天自动续签）；
   - 有 Apple Developer 账号（\$99/年）：可直接发 **TestFlight** 或上架 App Store。
2. **Mac 运行 `PangduStream.app`**：
   - 首次启动在「系统设置 → 隐私与安全性」勾选 **「屏幕录制」** 和 **「辅助功能（键鼠控制）」** 即可被 Android / iPhone 60FPS 远控；
   - 配置文件自动生成在 `~/Library/Application Support/PangduStream/host.env`（可修改 9 位设备码、访问密码与自建信令/中继地址）。
