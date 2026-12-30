package cn.pocket.assistant.integrations.weixin

import android.content.Context

/** Narrow seam for synthetic runtime tests. Production always uses encrypted local storage and HTTPS. */
internal interface WeixinGatewayDependencies {
    fun load(): WeixinRecord?
    fun save(record: WeixinRecord)
    fun now(): Long
    suspend fun updates(account: WeixinAccount, cursor: String, timeoutMs: Long): WeixinUpdates
    suspend fun reply(account: WeixinAccount, message: WeixinMessage, text: String, clientId: String)
}

internal class AndroidWeixinGatewayDependencies(context: Context, connectionId: String) : WeixinGatewayDependencies {
    private val store = WeixinStore(context.applicationContext, connectionId)
    private val client = WeixinClient()
    override fun load() = store.load()
    override fun save(record: WeixinRecord) = store.save(record)
    override fun now() = System.currentTimeMillis()
    override suspend fun updates(account: WeixinAccount, cursor: String, timeoutMs: Long) = client.updates(account, cursor, timeoutMs)
    override suspend fun reply(account: WeixinAccount, message: WeixinMessage, text: String, clientId: String) = client.reply(account, message, text, clientId)
}
