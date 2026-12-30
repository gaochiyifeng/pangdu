# Mika 手机执行内核

- 上游：https://github.com/wangzan101/Mika
- 固定版本：v0.1.38，提交 `5d3c7f9c0ce521812632674776b780a1b4bbf58a`（机器可读记录见 `MIKA_CONTROL_SOURCE.json`）。
- 许可证：Apache License 2.0。原文见 `MIKA_CONTROL_LICENSE.txt`，NOTICE 见 `MIKA_CONTROL_NOTICE.txt`，上游自带的第三方声明见 `MIKA_CONTROL_UPSTREAM_NOTICES.md`。
- 集成位置：`mika-control-core`、`mika-control-android`、`app/.../mika`。上游源码已直接并入这两个模块的 `src/main`，工程内不再另存一份原始快照；需要对照原文时请按上面的提交号从上游仓库获取。

## 胖嘟所做的修改

内核（`mika-control-core`）：

- 只保留 App 实际调用到的上游 core 文件；未被调用的远程控制、评测、OAuth、MCP、网页 CDP 等包没有并入。
- `RecoveryPermissions.kt` 把无障碍组件名映射改为胖嘟现有的 `PhoneAccessibilityService`，其余服务列表不变。
- 新增 `cn.pocket.assistant.mika.core.MikaControlRuntime`：工具白名单、取消与任务隔离。

Android 侧（`mika-control-android`）：

- 用一个小的手机服务宿主替换 Mika 的应用 / 界面服务定位器。
- 沿用胖嘟已有的无障碍服务组件，保留已安装的授权。
- 新增 `PangduPhoneController`、按任务划分的会话、实时应用许可、取消检查和按包名的占用登记。
- 在 ScreenPort 进出、shell 派发、节点修改和手势派发处重新核对实时授权。
- 读取主屏内容或把任务从主屏取回之前必须有明确的前台许可，不会自动回退到前台执行。
- 去掉回退到不受信任虚拟屏的路径；在实际创建的显示上校验 TRUSTED、OWN_FOCUS、STEAL_TOP_FOCUS_DISABLED。
- 恢复权限改为用户主动开启；提供同一 APK 的 USB / 无线配对和显式的已有 Root 启动，不执行 Root 操作。
- 临时改动的剪贴板会恢复，崩溃恢复副本用 Android Keystore AES-GCM 加密。
- 不包含 Mika 的悬浮界面、全应用任务引擎和无关的应用设置。

胖嘟自己的部分：模型请求、计费、会话与任务循环；在此之上新增任务隔离、实时应用范围与敏感操作许可、禁止支付、暂停取消、独立焦点核验。

Mika 的其他界面、账号登录、整机沙箱功能没有因此自动提供；权限与真机可用性需分别验证。

`WEIXIN_SOURCES.md` 只描述早期微信模块的改编，本文件描述 v0.010 起并入的手机执行组件。独立后台助手（`background-helper`）中改编自 Mika / scrcpy 的文件，其 LICENSE 和 NOTICE 随该目录提供。
