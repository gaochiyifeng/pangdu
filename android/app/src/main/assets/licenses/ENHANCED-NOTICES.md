# 胖嘟 v0.009 增强执行依赖声明

核验日期：2026-11-07。版本以本次 `build-v0009-dependencies.log` 的实际运行时解析结果为准。以下库由 Gradle 引入，胖嘟未修改这些上游库的源码；本项目新增执行服务、权限、文件工具及界面。上游源码归档、许可原文和 NOTICE 随 APK 的 `assets/licenses/` 及同版本源码包提供。

| 运行时组件 | 采用的许可 | 随包文件 | 固定来源 |
| --- | --- | --- | --- |
| `com.github.MuntashirAkon:libadb-android:3.1.1` | 从双许可中选 Apache-2.0；相关文件仍同时保留 BSD-3-Clause / MIT 条件 | `libadb-3.1.1-COPYING.txt`、`libadb-3.1.1-Apache-2.0.txt`、`libadb-3.1.1-BSD-3-Clause.txt`、`libadb-3.1.1-MIT.txt`、`libadb-3.1.1-SOURCE-NOTICES.txt` | [源码 c849886](https://github.com/MuntashirAkon/libadb-android/tree/c849886ebc6d48e7b46d967e78a6bb65c90c3b74)，完整 ZIP 在 `sources/` |
| `com.github.MuntashirAkon.spake2-java:spake2-android:2.2.1` | LGPL-3.0，含下述 native 子模块 | `SPAKE2-LGPL-3.0.txt`、`GPL-3.0.txt`、`SPAKE2-Android-SOURCE-NOTICES.txt` | [源码 7615ddd](https://github.com/MuntashirAkon/spake2-java/tree/7615ddd680b990e14513ebb66eac4cb0dbf82464)，完整 ZIP 在 `sources/` |
| SPAKE2 native 子模块 `spake2-c` | LGPL-3.0；SHA512 文件原许可为 LGPL-2.1-or-later，本分发采用 3.0；另含 ISC、MIT、Apache-2.0 与公有领域片段 | `SPAKE2-C-SOURCE-NOTICES.txt`、`SPAKE2-LGPL-3.0.txt`、`GPL-3.0.txt`、`Apache-2.0.txt` | [源码 0d15933](https://github.com/MuntashirAkon/spake2-c/tree/0d15933e5ba3e662cb01245a7ac0dc9fca3eac31)，完整 ZIP 在 `sources/` |
| `com.github.topjohnwu.libsu:core:6.0.0`、`service:6.0.0` | Apache-2.0 | `libsu-6.0.0-LICENSE.txt`、`libsu-6.0.0-SOURCE-NOTICES.txt` | [源码 8c3e80f](https://github.com/topjohnwu/libsu/tree/8c3e80ffe466b89ff875471e542d77e6a1b480c5)，完整 ZIP 在 `sources/` |
| `dev.rikka.shizuku:api/provider/aidl/shared:13.1.5` | MIT，Copyright (c) 2021 RikkaW | `Shizuku-API-13.1.5-LICENSE.txt` | [版本升级提交 fc653fa](https://github.com/RikkaApps/Shizuku-API/tree/fc653fa67b73388be5643763d30a5b11fec2c7cb)；四个 13.1.5 Maven sources JAR 在 `sources/`，准确对应发布坐标，不把分支 HEAD 当作发布源码 |
| `org.conscrypt:conscrypt-android:2.5.3` | Apache-2.0，附 Netty / Apache Harmony 声明及 BoringSSL 条款 | `Conscrypt-2.5.3-LICENSE.txt`、`Conscrypt-2.5.3-NOTICE.txt`、`Conscrypt-2.5.3-Netty-LICENSE.txt`、`Conscrypt-2.5.3-Harmony-LICENSE.txt` | [源码 fd209de](https://github.com/google/conscrypt/tree/fd209de6167201e4f3bca5b99c6db9f08d1843c6)，[固定归档](https://codeload.github.com/google/conscrypt/zip/fd209de6167201e4f3bca5b99c6db9f08d1843c6) |
| Conscrypt 内置 BoringSSL | OpenSSL、原 SSLeay、ISC、Fiat MIT 等，完整原文随包 | `Conscrypt-BoringSSL-49f0329-LICENSE.txt` | [源码 49f0329](https://github.com/google/boringssl/tree/49f0329110a1d93a5febc2bceceedc655d995420)，[固定归档](https://codeload.github.com/google/boringssl/zip/49f0329110a1d93a5febc2bceceedc655d995420)；提交号从实际 Conscrypt AAR 内 `org/conscrypt/conscrypt.properties` 提取 |
| `org.bouncycastle:bcpkix-jdk15to18/bcutil-jdk15to18/bcprov-jdk15to18:1.81` | Bouncy Castle 许可，原文的 MIT 条款 | `BouncyCastle-1.81-LICENSE.html` | [r1rv81 源码 228211e](https://github.com/bcgit/bc-java/tree/228211ecb973fe87fdd0fc4ab16ba0446ec1a29c)，[固定归档](https://codeload.github.com/bcgit/bc-java/zip/228211ecb973fe87fdd0fc4ab16ba0446ec1a29c) |
| `androidx.documentfile:documentfile:1.0.1` | Apache-2.0 | `Apache-2.0.txt`、`DocumentFile-1.0.1-SOURCE-NOTICES.txt` | [官方 1.0.1 sources JAR](https://dl.google.com/dl/android/maven2/androidx/documentfile/documentfile/1.0.1/documentfile-1.0.1-sources.jar)，随包位于 `sources/` |

## 必须保留的原始署名

LibADB 项目署名：Copyright 2021 Muntashir Al-Islam。其原始文件署名还包括 Copyright 2013 Cameron Gutman 与 Copyright 2013 Google Inc.；它们的 BSD / MIT 条款不能因选择 LibADB 的 Apache 分支而省略。完整实际源码注释摘录在 `libadb-3.1.1-SOURCE-NOTICES.txt`，避免只附带带占位符的通用许可证模板。

SPAKE2 Android/JNI：Copyright (C) 2021 Muntashir Al-Islam。Native SHA512：Copyright (C) 2007-2015 Free Software Foundation, Inc.；Copyright (C) 2021 Muntashir Al-Islam。Native 曲线/协议片段包括 Google、Muntashir Al-Islam 和 fiat-crypto authors 的 ISC/MIT 声明；`SPAKE2-C-SOURCE-NOTICES.txt` 保留逐文件原文。

Conscrypt：Copyright 2016 The Android Open Source Project，另含修改过的 Netty 和 Apache Harmony。BoringSSL 的原始致谢保留如下，其完整条件见上述 LICENSE：

> This product includes software developed by the OpenSSL Project for use in the OpenSSL Toolkit. (http://www.openssl.org/)

> This product includes cryptographic software written by Eric Young (eay@cryptsoft.com).

## LGPL 对应源码与替换

胖嘟包含 LGPL-3.0 的 SPAKE2 库。其 Java/JNI 及 native 子模块的完整固定版本源码、构建脚本和许可证均随本 APK 提供，不依赖未来上游链接继续可用。`sources/spake2-java-2.2.1-7615ddd.zip` 的 Git 子模块内容由相邻 `sources/spake2-c-0d15933.zip` 补齐；单独下载 GitHub 父仓库 ZIP 不包含子模块代码。

应用与库重组的说明见 [SPAKE2-RELINK.md](SPAKE2-RELINK.md)。本版不限制接收者为修改 LGPL 部分而重新构建或重链接应用，也不限制为调试此类修改而进行的逆向工程。对应应用源代码和构建配置应与本版 APK 一同提供；发布方发布 APK 时必须同时提供同版本源码包，不能仅提供第三方许可证文本。构建者可使用自己的 Android 签名密钥安装重建版本，无需胖嘟发布私钥；签名不同不能直接覆盖原安装。

## 核验记录

`ENHANCED-SOURCE-MANIFEST.json` 保存下载地址、字节数与 SHA-256；`ENHANCED-BINARY-MANIFEST.json` 保存此次实际解析 AAR/JAR 的坐标与 SHA-256。`Collect-EnhancedDependencyNotices.ps1` 可重新从固定来源收集原文与源码，执行不修改应用代码。

已核验许可文本、源码归档可读、源码子模块固定版本和二进制摘要。本轮未重编所有第三方库，不能据此宣称逐字节可重现其上游 AAR；第三方源码的重建步骤与应用集成验证是不同事项。独立 Shizuku 管理器、Root 管理器及用户另装工具不随本 APK 捆绑，适用各自许可。
