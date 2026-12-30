package cn.pocket.assistant.integrations.feishu

import android.content.Context
import cn.pocket.assistant.integrations.IntegrationConnection
import cn.pocket.assistant.integrations.IntegrationSendReceipt
import cn.pocket.assistant.integrations.IntegrationStore

/** Narrow seam for deterministic local tests; production always uses the verified official link. */
internal interface FeishuGatewayLink {
    suspend fun run(onMessage: suspend (FeishuInboundMessage) -> Boolean, onState: (FeishuTransportState) -> Unit)
    suspend fun reply(messageId: String, text: String): IntegrationSendReceipt
    fun close()
}

internal interface FeishuGatewayDependencies {
    fun readConnection(connectionId: String): IntegrationConnection?
    fun readRecords(): Map<String, FeishuGatewayRecord>
    fun writeRecords(records: Map<String, FeishuGatewayRecord>)
    fun createLink(connection: IntegrationConnection): FeishuGatewayLink
    fun createSession(record: FeishuGatewayRecord): FeishuGatewaySession = FeishuGatewaySession(record)
    fun now(): Long = System.currentTimeMillis()
}

internal class LocalFeishuGatewayDependencies(context: Context) : FeishuGatewayDependencies {
    private val integrations = IntegrationStore(context)
    private val access = FeishuGatewayStore(context)
    override fun readConnection(connectionId: String) = integrations.load().firstOrNull { it.id == connectionId }
    override fun readRecords() = access.load()
    override fun writeRecords(records: Map<String, FeishuGatewayRecord>) = access.save(records)
    override fun createLink(connection: IntegrationConnection): FeishuGatewayLink = object : FeishuGatewayLink {
        private val transport = FeishuTransport(connection)
        override suspend fun run(onMessage: suspend (FeishuInboundMessage) -> Boolean, onState: (FeishuTransportState) -> Unit) = transport.run(onMessage, onState)
        override suspend fun reply(messageId: String, text: String) = transport.reply(messageId, text)
        override fun close() = transport.close()
    }
}
