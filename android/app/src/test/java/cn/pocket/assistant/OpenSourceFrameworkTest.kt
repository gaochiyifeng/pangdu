package cn.pocket.assistant

import cn.pocket.assistant.extensions.OptionalPluginRegistry
import cn.pocket.assistant.pc.RelayPoolStore
import cn.pocket.assistant.pet.PetMind
import cn.pocket.assistant.ui.AiSetupGuide
import cn.pocket.assistant.workbench.ArtifactKind
import cn.pocket.assistant.workbench.WorkbenchStore
import org.junit.Assert.*
import org.junit.Test

class OpenSourceFrameworkTest {

    @Test
    fun tailscaleMeshIpv4DetectionMatchesRfc6598Only() {
        assertTrue(RelayPoolStore.isCgnatMeshIpv4("100.64.0.1"))
        assertTrue(RelayPoolStore.isCgnatMeshIpv4("100.101.42.9"))
        assertTrue(RelayPoolStore.isCgnatMeshIpv4("100.127.255.254"))
        assertFalse(RelayPoolStore.isCgnatMeshIpv4("100.63.255.255"))
        assertFalse(RelayPoolStore.isCgnatMeshIpv4("100.128.0.1"))
        assertFalse(RelayPoolStore.isCgnatMeshIpv4("192.168.1.100"))
        assertFalse(RelayPoolStore.isCgnatMeshIpv4("198.18.0.1"))
        assertFalse(RelayPoolStore.isCgnatMeshIpv4("not-an-ip"))
    }

    @Test
    fun oneClickSetupUriParsesSelfHostedServerCleanly() {
        val key = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val uri = "pangdu://setup?name=HomeCN&region=CN&id=relay.example.com:21116&relay=relay.example.com:21117&key=$key&control=https%3A%2F%2Frelay.example.com%2Fpangdu-relay"
        val node = RelayPoolStore.parseSetupUri(uri)
        assertEquals("HomeCN", node.name)
        assertEquals("CN", node.region)
        assertEquals("relay.example.com:21116", node.idServer)
        assertEquals("relay.example.com:21117", node.relayServer)
        assertEquals(key, node.publicKey)
        assertEquals("https://relay.example.com/pangdu-relay", node.controlRelayUrl)
        assertTrue(node.isPrimary)
        assertFalse(node.builtIn)
    }

    @Test
    fun aiSetupGuideRedactsSecretsBeforeLlmPrompt() {
        val fakeKey = "sk" + "-live1234567890abcdef"
        val dirty = "Use Bearer superSecretToken12345 with $fakeKey and password=MyVpsRoot!99"
        val clean = AiSetupGuide.sanitizeSecretsForLlm(dirty)
        assertFalse(clean.contains("superSecretToken12345"))
        assertFalse(clean.contains(fakeKey))
        assertFalse(clean.contains("MyVpsRoot!99"))
        assertTrue(clean.contains("<REDACTED_API_KEY>"))
    }

    @Test
    fun optionalPluginsDefaultOffInOpenSourcePureFrameworkMode() {
        OptionalPluginRegistry.all.forEach { plugin ->
            assertFalse("Plugin ${plugin.id} should default OFF in open-source mode", OptionalPluginRegistry.defaultEnabled(plugin.id, openSourceMode = true))
            assertTrue("Plugin ${plugin.id} stays ON in personal mode", OptionalPluginRegistry.defaultEnabled(plugin.id, openSourceMode = false))
        }
    }

    @Test
    fun workbenchExtractsHtmlMermaidCodeAndTablesAsArtifacts() {
        val sample = """
            Here is your architecture and report:
            ```mermaid
            flowchart LR
                A --> B
            ```
            ```html
            <div><h1>Dashboard</h1></div>
            ```
            | Engine | FPS |
            | --- | --- |
            | Pangdu | 60 |
        """.trimIndent()
        val artifacts = WorkbenchStore.extractArtifacts(sample)
        assertEquals(3, artifacts.size)
        assertEquals(ArtifactKind.MERMAID, artifacts[0].kind)
        assertEquals(ArtifactKind.HTML, artifacts[1].kind)
        assertEquals(ArtifactKind.TABLE, artifacts[2].kind)
    }

    @Test
    fun petMindReactsToCrossDevicePcAndMikaEvents() {
        val pet = PetMind()
        pet.onPcApprovalPending("Claude #1")
        assertEquals("raise", pet.currentAction)
        assertTrue(pet.bubbleText.orEmpty().contains("Claude #1"))

        pet.onPcAgentCompleted("Codex #2", success = true)
        assertEquals("cheer", pet.currentAction)
        assertTrue(pet.bubbleText.orEmpty().contains("已完工"))

        pet.onMikaActionStep("正在打开微信查消息")
        assertEquals("work", pet.currentAction)
        assertEquals("正在打开微信查消息", pet.bubbleText)

        pet.onWorkbenchArtifactReady("竞品看板")
        assertEquals("happy", pet.currentAction)
        assertTrue(pet.bubbleText.orEmpty().contains("竞品看板"))
    }
}
