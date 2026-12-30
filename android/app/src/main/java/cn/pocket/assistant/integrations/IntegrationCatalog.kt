package cn.pocket.assistant.integrations

enum class IntegrationFieldKind { TEXT, SECRET, HTTPS_URL }

data class IntegrationField(
    val key: String,
    val label: String,
    val hint: String = "",
    val kind: IntegrationFieldKind = IntegrationFieldKind.TEXT,
    val required: Boolean = true
)

data class IntegrationPlatform(
    val id: String,
    val name: String,
    val summary: String,
    val authentication: String,
    val fields: List<IntegrationField>,
    val steps: List<String>,
    val capability: String,
    val limitation: String,
    val tutorialUrl: String,
    val credentialTestAvailable: Boolean = false
)

/** Curated connection templates. A template is not an enabled message transport. */
object IntegrationCatalog {
    private fun text(key: String, label: String, hint: String = "", required: Boolean = true) = IntegrationField(key, label, hint, required = required)
    private fun secret(key: String, label: String, hint: String = "", required: Boolean = true) = IntegrationField(key, label, hint, IntegrationFieldKind.SECRET, required)
    private fun url(key: String, label: String, hint: String = "", required: Boolean = true) = IntegrationField(key, label, hint, IntegrationFieldKind.HTTPS_URL, required)

    val platforms: List<IntegrationPlatform> = listOf(
        IntegrationPlatform(
            "feishu", "飞书", "应用机器人 · 单聊收信与回复，另可授权主动发信", "使用企业自建应用的 App ID 和 App Secret。收件人看到的发送者是飞书机器人，不会显示为你的个人账号。",
            listOf(text("app_id", "App ID", "cli_ 开头的应用 ID"), secret("app_secret", "App Secret"),
                secret("encrypt_key", "Encrypt Key", "事件加密密钥；使用回调时按官方配置填写", false),
                secret("verification_token", "Verification Token", "事件校验凭证，非用户 Access Token", false)),
            listOf("在飞书开放平台创建企业自建应用，添加机器人。申请接收单聊消息和以应用身份发消息的权限，把使用者加入应用可用范围。",
                "在胖嘟填写应用凭据，点“测试凭据”。通过后点“开启消息连接”。",
                "在飞书的事件与回调中选择长连接，订阅 im.message.receive_v1，发布应用。长连接无需填写 Encrypt Key 或 Verification Token。",
                "连接在线后点“绑定我的飞书”。用自己的飞书账号私聊机器人，发送页面显示的绑定指令。回到胖嘟确认账号已绑定。",
                "用绑定账号私聊机器人，核对原会话里的回复。若还要主动发信，请另行添加并授权收件人，再发送实际测试消息。"),
            "手机接收绑定账号的单聊文字，机器人回复原会话。另可授权本机任务向指定用户或群发送机器人文字。",
            "不接收群聊或媒体，不以个人身份代发。断网或系统停止服务会中断收信。平台接受消息后仍无法确认对方是否收到或已读。",
            "https://open.feishu.cn/document/ukTMukTMukTM/uYDNxYjL2QTM24iN0EjN/event-subscription-configure-", true
        ),
        IntegrationPlatform(
            "weixin", "微信官方机器人", "扫码绑定或管理 · 仅回复绑定账号的原单聊", "用自己的微信扫码绑定机器人，然后在本机开启消息接收。",
            listOf(url("gateway_url", "胖嘟消息网关 HTTPS 地址", "服务器上线后填写"), secret("gateway_token", "网关访问凭证", "这是胖嘟网关凭证，不是模型 API Key"), text("account_id", "绑定账号标识", "由网关完成扫码绑定后返回", false)),
            listOf("获取登录二维码，仅用自己的微信扫码确认。", "返回胖嘟点“开启消息接收”，等待连接在线。", "私聊机器人发送文字，到原会话核对回复。手机和家电工具需另行授权。"),
            "微信机器人接收绑定账号的单聊文字并回复原会话。",
            "不读取好友列表或群聊，不以个人身份代发。不提供送达或已读回执。",
            "https://github.com/Tencent/openclaw-weixin"
        ),
        IntegrationPlatform(
            "wecom", "企业微信", "企业自建应用 · 配置预留", "企业 Corp ID + 应用 Agent ID + 应用 Secret。",
            listOf(text("corp_id", "Corp ID"), text("agent_id", "Agent ID"), secret("app_secret", "应用 Secret"), secret("callback_token", "回调 Token", required = false), secret("encoding_aes_key", "EncodingAESKey", required = false)),
            listOf("在企业微信管理后台创建自建应用并设置可见范围。", "在应用详情获取 Agent ID、Secret，在企业信息获取 Corp ID。", "服务器上线后按官方要求设置可信地址及接收消息回调，再配置可调用成员。"),
            "可通过企业应用接口推送消息，并接收配置范围内的应用事件。",
            "企业应用消息与普通个人微信好友聊天不同；对外客户和群需要对应业务接口与权限。本版仅保存配置和提供教程。",
            "https://developer.work.weixin.qq.com/document/path/90236"
        ),
        IntegrationPlatform(
            "dingtalk", "钉钉", "企业应用机器人 · 配置预留", "企业内部应用 Client ID / AppKey + Client Secret / AppSecret。",
            listOf(text("client_id", "Client ID / AppKey"), secret("client_secret", "Client Secret / AppSecret"), text("robot_code", "Robot Code", required = false)),
            listOf("在钉钉开放平台创建企业内部应用并添加机器人。", "配置需要的权限和机器人使用范围，记录应用凭据。", "后续网关接入 Stream 或事件回调；群自定义 Webhook 是另一种通道，不等同应用机器人。"),
            "可通过机器人接口与已授权会话交互，无需操作钉钉界面。",
            "机器人消息权限、群范围及主动消息能力由平台配置决定。本版尚未实现 Stream、校验或发送。",
            "https://open.dingtalk.com/document/development/robot-overview"
        ),
        IntegrationPlatform(
            "telegram", "Telegram", "Bot API · 可校验凭据", "通过官方 BotFather 创建机器人并获取 Bot Token。",
            listOf(secret("bot_token", "Bot Token", "例如 123456789:…")),
            listOf("在 Telegram 中打开官方 @BotFather，创建机器人并取得 Token。", "将 Token 填入本页，点“测试凭据”调用官方 getMe 核对机器人身份。", "用户先与机器人开始对话，群聊需加入机器人并配置权限；后续网关启用收取更新。"),
            "Bot API 支持已允许会话中的消息交互，可使用长轮询或 Webhook。",
            "getMe 不会发送消息，也不代表机器人能主动联系任意用户；群隐私模式影响可读取消息。当前接收与发送尚未接入。",
            "https://core.telegram.org/bots/tutorial", true
        ),
        IntegrationPlatform(
            "discord", "Discord", "Bot / OAuth2 · 配置预留", "在 Discord Developer Portal 创建应用和 Bot，通过 OAuth2 安装到允许的服务器。",
            listOf(text("application_id", "Application ID"), secret("bot_token", "Bot Token"), text("public_key", "Public Key", "用于后续交互签名验证", false)),
            listOf("创建 Discord Application，启用 Bot 并获取 Bot Token。", "按最小范围选择安装权限和所需 Intents，将机器人加入目标服务器。", "后续网关处理 Gateway 或交互事件，按频道权限调用消息接口。"),
            "以机器人身份处理指令和频道消息；可在服务端后台运行。",
            "使用官方 Bot 身份，不接入个人账号 self-bot。读取内容可能需要相应 Intent；本版仅提供配置模板。",
            "https://docs.discord.com/developers/quick-start/getting-started"
        ),
        IntegrationPlatform(
            "slack", "Slack", "OAuth 应用 · 配置预留", "Slack App OAuth 安装取得 Bot Token；用户身份授权需单独的 user scopes。",
            listOf(text("client_id", "Client ID"), secret("client_secret", "Client Secret"), secret("bot_token", "Bot User OAuth Token", "由工作区安装授权得到", false), secret("signing_secret", "Signing Secret", required = false)),
            listOf("在 Slack 开发平台创建 App，选择需要的 Bot scopes。", "安装到自己的工作区并授权；此版没有自动 OAuth 跳转和回调。", "后续网关配置 Events API 或 Socket Mode，再选择允许的频道。"),
            "应用可在授权工作区与频道收发消息、处理事件。",
            "Bot 与用户身份的令牌和权限不能混用。Socket Mode 还需单独 App-Level Token；本版尚未接入收发与授权续期。",
            "https://docs.slack.dev/authentication/installing-with-oauth/"
        ),
        IntegrationPlatform(
            "whatsapp", "WhatsApp Business", "Meta Cloud API · 配置预留", "Meta 企业应用、WhatsApp Business 号码与具有相应权限的 Access Token。",
            listOf(text("phone_number_id", "Phone Number ID"), text("business_account_id", "WhatsApp Business Account ID"), secret("access_token", "Access Token"), secret("app_secret", "App Secret", "用于后续 Webhook 验签", false), secret("verify_token", "Webhook Verify Token", required = false)),
            listOf("在 Meta 开发者平台创建对应企业应用并添加 WhatsApp。", "完成业务账号和号码配置，获取号码 ID 及获授权的访问令牌。", "服务器上线后配置 Webhook、消息模板和允许联系人。"),
            "通过 Cloud API 处理企业号码消息，手机无需打开 WhatsApp。",
            "这是企业号码通道，不是个人账号全量聊天接管；主动消息受模板、会话窗口及平台规则约束。本版不发消息。",
            "https://developers.facebook.com/docs/whatsapp/cloud-api/get-started"
        ),
        IntegrationPlatform(
            "qq", "QQ 官方机器人", "QQ 开放平台 · 配置预留", "在 QQ 开放平台创建机器人，使用 App ID 和 App Secret。",
            listOf(text("app_id", "App ID"), secret("app_secret", "App Secret")),
            listOf("在 QQ 开放平台注册并完成所需主体认证。", "创建机器人，按账号能力配置频道、群或单聊服务范围。", "后续网关连接官方事件通道，完成所需发布配置后才启用实际会话。"),
            "QQ 官方机器人提供频道、群和单聊等场景，具体开放能力按账号范围决定。",
            "机器人与个人 QQ 号不同；此版没有接入凭据测试、事件接收或主动发送。",
            "https://bot.q.qq.com/wiki/"
        ),
        IntegrationPlatform(
            "matrix", "Matrix", "Client-Server API · 配置预留", "使用自己的 homeserver 和已登录账号的 Access Token。",
            listOf(url("homeserver", "Homeserver HTTPS 地址"), text("user_id", "Matrix User ID", "@name:example.org"), secret("access_token", "Access Token")),
            listOf("准备自己的 Matrix homeserver 账号或机器人专用账号。", "通过服务端支持的登录方式获取访问令牌并加入需要的房间。", "后续适配同步、发消息及加密设备会话；这里只保存连接信息。"),
            "可在加入且有权限的房间使用标准客户端接口。",
            "端到端加密房间还需要密钥与设备验证，不能仅凭 Access Token 宣称可读取。本版不对填写的服务器发起请求。",
            "https://spec.matrix.org/latest/client-server-api/"
        ),
        IntegrationPlatform(
            "teams", "Microsoft Teams", "Teams 应用 / Entra · 配置预留", "注册 Teams 应用和 Microsoft Entra 应用；按对应服务配置应用身份。",
            listOf(text("tenant_id", "Tenant ID"), text("client_id", "Client ID"), secret("client_secret", "Client Secret"), text("bot_id", "Bot / Application ID", required = false)),
            listOf("按官方 Teams 开发文档创建应用及机器人，完成组织要求的应用注册。", "记录租户与应用身份，配置允许安装范围和所需权限。", "后续部署网关回调并安装到个人、群或团队，再验证具体会话能力。"),
            "Teams 机器人和平台 API 可处理授权会话、卡片与应用事件。",
            "机器人权限与 Microsoft Graph 用户权限不同；管理员策略可能限制安装和代发。本版仅预留配置。",
            "https://learn.microsoft.com/en-us/microsoftteams/platform/overview"
        )
    )

    fun find(id: String): IntegrationPlatform? = platforms.firstOrNull { it.id == id }
    fun search(query: String): List<IntegrationPlatform> = platforms.filter {
        query.isBlank() || "${it.name} ${it.id} ${it.summary}".contains(query.trim(), ignoreCase = true)
    }
}
