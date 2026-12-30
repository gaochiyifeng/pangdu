# SPAKE2 对应源码、重新构建与替换

本文件说明如何用修改后的 LGPL SPAKE2 库重新构建胖嘟 v0.011。原文许可为相邻 `SPAKE2-LGPL-3.0.txt` 与 `GPL-3.0.txt`。库源码未在胖嘟中修改；完整应用源码和 Gradle 配置随本版源码包提供。允许为修改 LGPL 库进行重组、重链接及调试修改所需的逆向工程。

## 固定源码

| 内容 | 固定提交 / SHA-256 | 本地文件 |
| --- | --- | --- |
| spake2-java，JitPack 坐标版本 2.2.1 | commit `7615ddd680b990e14513ebb66eac4cb0dbf82464`；ZIP SHA-256 `7c8cf3220d9b528a21093b4cc78bd2b4616fba3c3209877d7194aa9e6c149434` | `sources/spake2-java-2.2.1-7615ddd.zip` |
| spake2-c，父仓库固定的 Git 子模块 | commit `0d15933e5ba3e662cb01245a7ac0dc9fca3eac31`；ZIP SHA-256 `0f1ae5da428e4f8ddea49e0e33dcfe07d2ac2114443793b8508bdc4dd48e1eec` | `sources/spake2-c-0d15933.zip` |

在线备份：[Java/JNI 固定源码](https://codeload.github.com/MuntashirAkon/spake2-java/zip/7615ddd680b990e14513ebb66eac4cb0dbf82464)、[C 固定源码](https://codeload.github.com/MuntashirAkon/spake2-c/zip/0d15933e5ba3e662cb01245a7ac0dc9fca3eac31)。所有归档仍保留各自原始许可证和构建文件。

## 组装和构建库

1. 将两个 ZIP 解压到新的开发目录。把 `spake2-c-0d15933...` 目录的**内容**放到 Java 仓库的 `android/src/main/cpp/spake2-c/`。该目录应直接包含 `spake2.c`、`sha512.c`、`ed25519.h`、`curve25519_32.h` 和 `include/`，不要多嵌套一层目录。
2. 安装 JDK 17、Android SDK Platform 35、Build Tools 35.0.0、CMake 和 Android NDK。上游固定版本使用 Android Gradle Plugin 8.9.2；可用兼容的 Gradle 8.11.1 运行，胖嘟源码的构建工具也使用此版本。上游 ZIP 的 wrapper 指向 Gradle 9.0.0；如果与本机 AGP 不兼容，显式调用 Gradle 8.11.1，不需要改动库算法代码。NDK/CMake 可通过 Android Studio 的 SDK Manager 安装；若需要固定工具链，在 `android/build.gradle` 的 `android {}` 中写入已安装的 `ndkVersion` 与 `externalNativeBuild.cmake.version`。
3. 在 Java 仓库根目录创建自己的 `local.properties` 指向 Android SDK，例如 `sdk.dir=C:/Android/Sdk`。不要复制他人的凭据、签名文件或 SDK 绝对路径。
4. 可修改 Java/JNI 包中的实现或 `spake2-c` 算法；保持 `io.github.muntashirakon.crypto.spake2` 的公开接口与 `libspake2.so` JNI 方法兼容。执行：

   ```powershell
   & 'C:/Tools/gradle-8.11.1/bin/gradle.bat' :android:assembleRelease
   ```

5. 输出通常在 `android/build/outputs/aar/android-release.aar`，含 `classes.jar` 和各 ABI 的 `jni/*/libspake2.so`。上游 `android/build.gradle` 内部还保留 `version = '2.2.0'`；本版通过 JitPack 的 **2.2.1 标签/上述提交**取源码，不能用内部版本字符串替代固定提交识别。

这些步骤依据随包的真实 Gradle/CMake 文件给出，本轮没有执行一次完整的第三方库重建，也没有承诺使用不同 NDK 或签名能生成逐字节相同的 AAR/APK。

## 将修改后的库链接进胖嘟

在胖嘟源码的独立副本进行以下修改；原版当前 Gradle 配置没有被这份说明修改。

1. 将重建的 AAR 复制到 `app/libs/spake2-android-rebuilt.aar`。
2. 在 `app/build.gradle.kts` 中排除 LibADB 原来的 SPAKE2 传递依赖，再加入替换 AAR：

   ```kotlin
   configurations.configureEach {
       exclude(group = "com.github.MuntashirAkon.spake2-java", module = "spake2-android")
   }
   dependencies {
       implementation(files("libs/spake2-android-rebuilt.aar"))
   }
   ```

3. 保留 LibADB、Bouncy Castle、Conscrypt 及现有 AndroidX 依赖；它们与 SPAKE2 是不同组件。保留本目录的 LGPL/GPL 原文、出处及修改说明。
4. 在胖嘟 Android 工程根目录执行 `gradle :app:assembleDebug`（或使用项目随带、与工程匹配的 Gradle 启动方式）。Debug 构建会使用构建者自己的本地 debug 密钥，不需要胖嘟发布密钥。也可以按 Android 标准流程用自己的密钥签署 release APK。
5. 将重建 APK 安装到自己授权的 Android 14+ 设备，重新授予必要权限并验证无线 ADB 配对与连接。签名和原安装不一致时，Android 不允许 `install -r` 覆盖；应先通过应用现有导出方式保留所需数据，再自行决定卸载原安装，或在独立开发副本中更改 applicationId 并同步相关配置。不要在没有备份的情况下自动卸载。

应用不要求使用不可替换的发布签名来运行 SPAKE2；服务校验取当前已安装 APK 的身份，不用于禁止用户替换 LGPL 库。无线调试的设备授权仍由 Android 控制。重建版本不应沿用原发布者的更新签名或声称是官方包。

## 发布配套

与 APK 一起提供同版本胖嘟源码 ZIP（包括 `app/`、根目录和 app 的 Gradle 配置、`gradle.properties`、本目录及所需非系统构建资源），使接收者能够进行以上重链接。只提供两个 LGPL 库 ZIP 而缺少对应应用代码，不等同于交付可重组的应用。不要将开发者的 API Key、ADB 私钥、服务器凭据或签名私钥放进源码包。

## 当前版本的重建核对

以上 v0.011 是早期验证记录。本版沿用两份固定库源码。配套应用源码还需包含 mika-control-core、mika-control-android、background-helper、构建脚本和所用模块。请使用个人调试签名在独立开发环境验证替换后的库，保留原安装。正式发行前须将该版本的完整应用源码或满足重链接要求的材料与安装包共同提供，并记录实际重建结果。
