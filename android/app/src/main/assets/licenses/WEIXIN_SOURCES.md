# 微信通道来源与修改记录

胖嘟 v0.006 的 Android 微信通道包含对下列开源实现的改编与协议对照。未包含上游项目全部功能，未声称获得微信个人账号的任意联系人或群聊控制权限。

## Mika

- 项目：https://github.com/wangzan101/Mika
- 固定修订：`188ffe4205d860775b0e8cf6d1ecec9465fe33e8`
- 许可证：Apache License 2.0，原文见 [WEIXIN_MIKA_APACHE_2_0.txt](WEIXIN_MIKA_APACHE_2_0.txt)。著作权属于 Mika 项目的原作者与贡献者；本说明不替代原始许可证。
- 改编来源：`core/src/main/kotlin/com/wangzan101/mika/core/wechat/WechatApi.kt`；`app/src/main/java/com/wangzan101/mika/wechat/WechatChannel.kt`、`WechatRuntime.kt`、`WechatService.kt`、`WechatStore.kt`。
- 胖嘟修改：使用现有多模型任务处理器与 Compose 设置页；采用 org.json、受信任 HTTPS 来源校验、绑定账号单聊、独立手机工具授权、持久化防重、取消隔离、发送结果未知时不重发；记录以 Android Keystore AES-GCM 加密并排除系统备份。没有拷贝 Mika 全部客户端或权限实现。

## Tencent openclaw-weixin

- 项目：https://github.com/Tencent/openclaw-weixin
- 固定修订：`874637a0dbc24050f72d1385add4fc6170a2d726`；源码包版本 `2.4.10`。
- Copyright (C) 2026 Tencent. All rights reserved.
- 许可证：MIT，完整版权及许可文本见 [WEIXIN_TENCENT_MIT.txt](WEIXIN_TENCENT_MIT.txt)。
- 协议对照：`docs/protocol_zh_CN.md`、`src/api/api.ts`、`src/auth/login-qr.ts`、`src/monitor/monitor.ts`、`src/channel.ts`。
- 胖嘟修改：将二维码授权、长轮询和文本回复协议实现为原生 Android 客户端；`iLink-App-ClientVersion` 采用语义版本移位编码，`X-WECHAT-UIN` 采用随机 uint32 的十进制字符串再 Base64；保留受信任的授权重定向。版本和 agent 字段标识胖嘟，不冒用上游插件版本。
- 当前只回复已绑定账号入站消息的原始 `context_token`；不包含音频、图片、群聊、任意联系人代发或服务端账号撤销。

## ZXing

- 组件：`com.google.zxing:core:3.5.3`，用于本地绘制微信授权二维码。
- 项目：https://github.com/zxing/zxing
- 许可证：Apache License 2.0，正文见 [Apache-2.0.txt](Apache-2.0.txt)。未修改 ZXing 源码。

以上来源核对日期：2026-11-07。真实平台授权、可用性和投递仍需独立验收；开源许可不等于平台账号授权。
