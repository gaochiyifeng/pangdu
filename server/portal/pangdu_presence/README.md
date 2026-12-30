# 胖嘟 · 可选在线地址簿

这个独立的 FastAPI 应用只为已配对的手机查找电脑近期公布的公网地址和 SSH 端口。它没有接入官网、账号中心、更新通道或生产部署流程。它不提供公网穿透、转发、远程控制或登录授权。设备还需能直接互访，手机仍需核对原 SSH 指纹。空地址列表代表电脑近期发过状态，但没有可用的公网地址。

## 使用独立源码包

解压 `pangdu-presence-v0.014-source.zip` 后进入 `portal` 目录。服务和测试使用 CPython 3.12。压缩包含代码、测试、这份说明、两份依赖清单，以及根目录的 LICENSE 和 NOTICE。没有密钥、运行配置、门户程序或第三方安装包。

先用可信渠道给出的 SHA-256 核对压缩包，再在隔离环境安装依赖。以下命令只安装环境与运行测试，不开放端口。安装时需能访问对应版本的软件包或使用已准备好的本地包目录。

```powershell
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r pangdu_presence/requirements-dev.txt
.\.venv\Scripts\python.exe -B -m pytest -q -p no:cacheprovider --tb=short pangdu_presence
```

只运行服务时可改为安装 `pangdu_presence/requirements.txt`。下文的 `python` 代表已安装所需依赖的解释器。仓库维护者可在完整项目根目录执行 `python -B portal/pangdu_presence/package_source.py --verify`，逐字节核对源码 ZIP 和同名 `.sha256`。首次生成时省略 `--verify`，已有文件不会被覆盖。工具只随完整项目保留。

## 接入配置

1. 使用独立的 [运行依赖](requirements.txt)。测试时使用 [开发依赖](requirements-dev.txt)，其中已包含运行依赖。本地使用 Python 3.12、FastAPI 0.162.2、cryptography 50.0.2。
2. 每台电脑分别分配 32 字节随机发布密钥，将小写十六进制形式保存在受保护的外部配置中。电脑与服务端持有对应值。手机使用已有配对密钥签署自己的查询，不需要电脑的发布密钥。请勿把密钥写进仓库或命令行。
3. 将电脑公开 SSH 指纹完整字符串按 UTF-8 编码后做 SHA-256，取 64 位小写十六进制作为主机标识。不要去掉指纹中的 `SHA256:` 前缀。各主机标识与其发布密钥组成一个非空 JSON 对象，键和值均为 64 位小写十六进制。配置文件使用 UTF-8，最大 1 MiB，不能有重复键。
4. 将环境变量 `PANGDU_PRESENCE_KEY_FILE` 设置为配置文件的绝对路径。工厂启动时读取一次，缺失、空白或格式不正确时会停止启动。变更密钥后需重启。

在 `portal` 目录中可使用以下命令启动本机单进程服务，默认只绑定本机地址。启动后有 61 秒自动保护期，详见下文。

```powershell
python -B -m uvicorn pangdu_presence:create_from_config --factory --host 127.0.0.1 --port 8765 --workers 1 --no-access-log
```

仅导入模块时不会读取配置或创建监听。实际启动使用 `create_from_config()`。`create_app(keys, clock)` 仅供协议单测，不附带启动保护。两个入口都接受返回 Unix 毫秒整数的 `clock` 函数，便于离线校验时序。生产环境如需启用，应独立使用 HTTPS、单进程、准确校时和请求限流。关闭请求正文、查询参数、设备地址和签名的日志采集，限制请求体和读取时间。此处没有执行部署。

## 客户端约定

两个 POST 请求均为 UTF-8 的 `application/json` 对象，最多 16 KiB。禁止查询参数、重复字段、额外字段或压缩内容。`ts` 为 Unix 毫秒整数，允许与服务端相差最多 30 秒。`nonce` 为每次独立生成的 16 字节随机数，用 32 位小写十六进制表示。签名用原始数组顺序、ASCII 字符和单个 LF 分隔，下列每段末尾均不加换行。

### 发布 `POST /v1/presence/publish`

字段为 `host`、`ts`、`nonce`、`phones`、`addresses`、`port`、`mac`。`phones` 中最多有 100 个互不重复的手机标识。`addresses` 最多包含一个公网 IPv4 和一个公网 IPv6 文字地址，允许空列表。`port` 为 1 至 65535 的整数。签名内容为下列七行，最后两行分别为对应数组用英文逗号拼接的结果。空数组仍须保留该空字段的分隔符。

```text
pangdu-presence-v1
host
ts
nonce
port
phones
addresses
```

`mac` 是使用发布密钥原始 32 字节计算的 HMAC-SHA256 小写十六进制。发布成功返回 `{"ok":true}`。同一电脑的时间戳必须严格递增。每次上报替换该电脑的完整授权列表，移除的手机立即失去查询权限。发布空 `phones` 清空电脑记录。电脑应在撤销配对时立即同步新的完整列表。

### 查询 `POST /v1/presence/lookup`

字段为 `host`、`ts`、`nonce`、`modulus` 和 `signature`。RSA 模数按 384 字节无符号大端编码，手机标识为这 384 字节的 SHA-256 小写十六进制。使用 RSA 3072、指数 65537、PKCS#1 v1.5 和 SHA-256 签署下列四行。模数和签名分别使用标准 Base64 编码。

```text
pangdu-lookup-v1
host
ts
nonce
```

成功返回 `host`、查询 `nonce`、`seen`、`addresses`、`port`。其中 `seen` 为电脑发布时的时间戳。未知设备、未配对、过期、重放、签名或格式错误均返回空 404。响应禁止缓存。服务端不提供列表或公开文档路由。

## 有效期和重启

状态只存在应用进程内。记录从接收时间和发布时间两者中较早的时刻算起，90 秒后查询即失效。每次请求及每五秒清理过期数据。成功请求的随机数保留到对应时间戳的接受窗口结束，各电脑的发布方和各配对手机分别最多保留 256 个有效随机数。达到上限后拒绝新请求，保留未过期记录。撤销后仍保留最近发布时间，防止旧发布覆盖新状态。

每次启动都会清空地址、随机数和最近发布时间。`create_from_config()` 会从加载配置时起自动保护 61,000 毫秒。此期间两条接口对所有请求返回空 404，不阻塞进程、不排队、不要求人工启停。保护期结束后自动恢复，应让电脑用新的时间戳和随机数重新发布，再由手机重新查询。

上一实例可能接受过比服务时钟快 30 秒的请求，这些请求经过另外 30 秒才全部过期。保护期覆盖完整的 60 秒并留有 1 秒余量。此保证依赖前后实例不并行运行且服务时钟不回拨。请勿使用多进程、热重载或重叠切换。多实例或需要立即恢复服务的场景仍需持久化共享重放记录。

## 离线验证

在 `portal` 目录用已安装开发依赖的 Python 执行以下命令。测试使用临时密钥、临时配置文件、可控时间和 FastAPI TestClient。Uvicorn 测试仅加载工厂，不绑定端口。地址仅作为文字测试数据，不产生对外请求。

```powershell
python -B -m pytest -q -p no:cacheprovider --tb=short pangdu_presence
```
