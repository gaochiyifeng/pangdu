# Windows 连接助手发布与回退

官网入口为 [下载页面](../static/download.html#windows)。正式通道默认关闭，仅新站同源提供 `/updates/windows/latest.json` 与 `/updates/windows/files/`。旧域不存在 Windows 下载代理。没有经过审核的清单和文件时，页面不展示下载链接，保留手动连接指南。不得把交付目录、桌面测试产物或其他站点配置为备用下载源。

上线前从下载页分别进入[局域网连接](../static/help.html#computer)、[内置桌面](../static/help.html#desktop)、[会话状态](../static/help.html#sessions)与[手机确认电脑任务](../static/help.html#pc-task)。对照包内 INSTALL.txt 核验入口与授权流程。扫码只添加电脑，内置桌面需本人在电脑确认，默认只读，控制另行授权。PangduStream 为可选第三方应用。官网只提供说明和已核准的安装包，不处理手机与电脑之间的会话。

## 交付清单

主站默认地址为 `https://updates.example.com/updates/windows/latest.json`。字段固定，下列顺序用于签名。每个值使用其十进制数字或原始字符串，不带 JSON 引号。取 UTF-8 字节长度的四字节大端无符号表示，再追加该字节串。按顺序拼接全部字段，使用 RSA 3072 位或以上、PKCS#1 v1.5 和 SHA-256 签名。另加 `signature` 字段，使用标准 Base64。清单限 64 KiB，字段不得缺失、重复或额外添加。

| 顺序 | 字段 | 约束 |
| --- | --- | --- |
| 1–3 | schemaVersion、channel、keyId | 整数 1，字符串 windows，公钥标识限 1–64 位英文字母、数字、下划线或短横 |
| 4–5 | issuedAt、expiresAt | 正整数 UTC 秒，签发时间最多领先 300 秒，有效期不超过 31 天，到期前由发行方重新签发 |
| 6–8 | product、versionCode、versionName | pangdu-link，整数 14 至 2100000000，显示版本为两段点分数字，总长不超过 32 字符 |
| 9–11 | url、sha256、sizeBytes | 同源绝对 HTTPS 地址，64 位小写十六进制，1 至 104857600 字节 |
| 12 | notes | 非空文本，最多 4000 个 UTF-16 代码单元 |

下载文件名固定为 `pangdu-link-{versionName}-{sha256前12位}.zip`。ZIP 顶层仅允许 pangdu-link.exe、INSTALL.txt、THIRD_PARTY_NOTICES.txt、LICENSE、NOTICE 五个非空文件。服务端每次读取与下载都会核验签字、时效、发布审批的文件散列、版本、包名和归档成员。浏览器依赖同源 HTTPS 服务端完成验签。

## 发布

1. 在独立的发布环境构建候选程序，核对 Windows 版本资源、运行行为、文件清单、许可和完整性。完成发布者代码签名、恶意软件检测与人工复核。发布清单的 RSA 签字不能代替 Windows Authenticode。站点没有验证程序内部版本资源或 Authenticode 的能力，由发布流程单独核实。
2. 仅在审核完成后将确认的 ZIP SHA-256、内部版本号和受信公钥通过独立部署参数配置。使用 `PANGDU_WINDOWS_RELEASE_DIR` 指向本渠道只读目录，`PANGDU_WINDOWS_PUBLIC_KEYS` 为 keyId 到 DER SubjectPublicKeyInfo 标准 Base64 的 JSON 映射，`PANGDU_WINDOWS_VERSION_CODE` 与 `PANGDU_WINDOWS_APPROVED_SHA256` 精确对应本次审核结果。测试公钥、临时签字和未签名内测包不得用于生产。网站无须持有签名私钥。
3. 先在独立目录准备 files 子目录及签名后的 latest.json，在候选服务上校验清单、页面和 ZIP 下载散列，再切换到新目录与对应配置。不得让反向代理绕过应用直接提供文件。桌面端须内置相应的受信公钥。密钥轮换应提前预置新公钥。
4. 变更后复测官网、电脑更新检查与两条 Android 渠道。服务器不负责执行或安装程序。若发生版本不一致，先撤下下载，再定位原因。

## 回退

撤下当前清单或停用 Windows 发布目录后，清单返回 503，旧链接直接下载返回 404。使用上一套已审核且未过期的只读目录和对应公钥、审批散列、版本号恢复站点服务。已升级的设备需要更高内部版本号的修复包。回退不应覆盖用户目录或移除终端授权。

## 本地验证

在 portal 目录执行 `python -m pytest -q`，49 项通过，含 14 项临时密钥的 [Windows 通道检查](../tests/test_windows.py)和两项[新旧站指南与入口检查](../tests/test_ccapis.py)。测试 ZIP 仅含不可执行的文本。此前已用 Chrome 在 320、390、768 和 1440 像素宽度复核未发布、可下载、展开散列和旧入口禁用状态。本轮用模拟页面节点检查 20 个指南主题的切换和关联链接。未使用发行凭据或向公网发布文件。
