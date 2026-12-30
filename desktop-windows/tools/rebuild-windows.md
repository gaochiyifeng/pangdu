# 胖嘟连接助手 v0.014 · Windows 源码与独立重建

本页位于 `pc/pangdu-link/tools/`。以下命令在含 `LICENSE`、`NOTICE` 和 `pc` 的根目录运行。Windows 源码 ZIP 可单独重建，桌面程序仍需使用下文两项外部依赖。源码交付和便携程序 ZIP 各有自己的摘要。

## 生成与校验源码包

使用 Python 3.11 或更新版本。以下使用 Windows 启动器 `py -3.13`。其他环境可换成已安装的 Python 3.11 以上版本的解释器路径。打包和校验仅依赖标准库。先从项目根目录运行测试、预览和打包。每条命令退出码应为 0，失败时先排查错误。

```powershell
py -3.13 -B pc/pangdu-link/tools/test_package_windows_source.py -v
py -3.13 -B pc/pangdu-link/tools/package_windows_source.py --dry-run
py -3.13 -B pc/pangdu-link/tools/package_windows_source.py
py -3.13 -B pc/pangdu-link/tools/package_windows_source.py --verify
```

默认输出到 `交付`。若已有同名文件，打包会停止。可给打包与校验两条命令加相同的 `--output` 参数，指定新目录。三个输出文件共用前缀 `pangdu-link-v0.014-windows-source`。

| 后缀 | 用途 |
| --- | --- |
| `.zip` | 固定文件顺序、时间和权限，原样保存内容。根目录含 `WINDOWS-SOURCE-MANIFEST.json` |
| `.json` | 与 ZIP 中的文件清单完全相同。列出每项路径、字节数和 SHA-256，另列外部依赖摘要 |
| `.zip.sha256` | 完整源码 ZIP 的 SHA-256 及文件名 |

`--verify` 用当前源码重新生成预期字节，逐一比对三个文件，包括压缩包中的额外条目和顺序。源码原始字节必须一致，换行转换也会改变摘要。`--verify-tree` 只比较已解压清单与指定文件，允许本地生成的构建目录存在。完整交付校验应同时使用 `--verify`。

打包只读取清单内的源码、测试、说明、构建工具及许可。`BUILD_INPUTS` 列出 v0.014 的必需文件。后续新增的 C# 文件需在 `build.ps1` 中显式写成 `(Join-Path $PSScriptRoot "NewFeature.cs")` 或 `(Join-Path $PSScriptRoot "tests\NewChecks.cs")`。打包工具只读取文字，不执行构建脚本。它忽略未登记文件，拒绝通配符、越界路径、链接、重解析点、二进制输入及部分疑似私密内容。电脑上的登录资料、配对记录、构建缓存、网页原型、Android、服务端和历史发行包均不在清单中。发布前仍需逐项确认允许公开的内容。根目录保留项目级 GNU GPL-3.0 许可和原始 NOTICE（商业双许可说明）。Windows 用到的 QRCoder 许可见 [THIRD_PARTY_NOTICES.txt](../THIRD_PARTY_NOTICES.txt)。

## 核对后解压

先从独立可信渠道核对源码包摘要和发布身份，再运行随包脚本。同一下载中的校验文件只用于检查内容一致性。以下示例在三个交付文件所在目录执行，使用新的临时目录。

```powershell
$release = (Get-Location).Path
$zip = Join-Path $release 'pangdu-link-v0.014-windows-source.zip'
$actual = (Get-FileHash -Algorithm SHA256 -LiteralPath $zip).Hash
if ((Get-Content -LiteralPath "$zip.sha256" -Raw).Trim() -ne "$actual  pangdu-link-v0.014-windows-source.zip") { throw 'Source hash mismatch' }
$work = Join-Path $env:TEMP ('pangdu-rebuild-' + [guid]::NewGuid().ToString('N'))
Expand-Archive -LiteralPath $zip -DestinationPath $work
Set-Location -LiteralPath $work
py -3.13 -B pc/pangdu-link/tools/package_windows_source.py --verify-tree
py -3.13 -B pc/pangdu-link/tools/package_windows_source.py --verify --output $release
```

## 本地编译和自检

使用 Windows 10 1809 以上或 Windows 11、Windows PowerShell 5.1、.NET Framework 4.8 的 64 位 `csc.exe` 和 JDK 17。终端测试使用 Windows ConPTY。JDK 目录下需有 `bin\java.exe` 和 `bin\javac.exe`。构建脚本不下载文件。可先在联网设备取得以下依赖，核对摘要后离线构建。

| 用途 | 来源和文件 | 文件 SHA-256 |
| --- | --- | --- |
| 连接码生成，嵌入程序 | [QRCoder 1.6.0 NuGet 包](https://www.nuget.org/packages/QRCoder/1.6.0)，按 ZIP 解压并取 `lib/net40/QRCoder.dll`。校验 DLL 本身 | `5ae2792c76262943a4e34140bbd64b2aa7d9ed5c5822680c00d9eaa322412680` |
| 截图扫码测试 | [ZXing core 3.5.3](https://repo.maven.apache.org/maven2/com/google/zxing/core/3.5.3/core-3.5.3.jar)，仅测试使用 | `8d8064c1636fdaef7189dd9055c7d59950a8940a12f2293956446ec3c109fd82` |

将两个文件放在 `$work\deps` 下，设置 `JAVA_HOME` 指向 JDK 17。请显式指定库文件路径，避免依赖原开发机的缓存。构建前脚本再次检查两项摘要。

```powershell
$qr = Join-Path $work 'deps\QRCoder.dll'
$zx = Join-Path $work 'deps\core-3.5.3.jar'
powershell.exe -NoProfile -File .\pc\pangdu-link\build.ps1 -JavaHome $env:JAVA_HOME -QrLibrary $qr -ZxingJar $zx
if ($LASTEXITCODE -ne 0) { throw 'Build or checks failed' }
Get-FileHash -LiteralPath .\pc\pangdu-link\build\pangdu-link.exe -Algorithm SHA256
py -3.13 -B pc/pangdu-link/tools/package_windows_source.py --verify --output $release
```

编译和测试均通过后，可在同一条构建命令末尾加入 `-Package -Delivery "$work\portable"`，生成便携 ZIP 和摘要。自检使用临时数据与模拟会话。真机配对、网络和真实桌面仍需另验。原始编译器和便携压缩工具可能写入不同时间戳或模块标识，重建的 EXE 和便携 ZIP 不保证逐字节相同。

同批交付时，从核验后的源码包解压并构建便携程序。把源码 ZIP、便携 ZIP、最终测试文件的摘要及实测结果写在同一批次记录中。此脚本只生成 Windows 源码交付件，不修改 GitHub 附件清单、签名或官网更新状态。
