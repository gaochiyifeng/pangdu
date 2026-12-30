# 胖嘟 (PocketAssistant) 第三方开源许可与声明目录（T80-04）

本目录集中存放胖嘟使用的所有第三方开源组件的许可证原文、NOTICE 声明、修改说明以及 LGPL/GPL 独立组件的源码压缩包（`sources/`）。

## 1. 打包与分发规则
- 构建 Android 安装包时，本目录下的全部文件与 `sources/` 子目录会完整打入 APK 的 `assets/licenses/` 目录。
- 在 App 内的 **“设置 → 关于胖嘟”** 页面中，读取 `index.json` 与 `THIRD_PARTY_NOTICES.md`，支持用户逐一点开查看各组件的许可证原文及 `SPAKE2-RELINK.md` 重链接说明。

## 2. 新增第三方代码的登记要求
1. 永久保留上游源码文件头的 Copyright 与 SPDX 许可证声明；
2. 若修改了 Apache-2.0 协议的文件，在文件头版权行下方注明 `// Modified by Pangdu: <修改说明>`；
3. 将对应组件的许可证原文放入本目录，并在 `THIRD_PARTY_NOTICES.md` 与 `index.json` 中新增条目。
