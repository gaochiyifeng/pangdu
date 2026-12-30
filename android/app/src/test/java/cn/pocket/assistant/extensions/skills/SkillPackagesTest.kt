package cn.pocket.assistant.extensions.skills

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SkillPackagesTest {
    private val basic = "---\nname: storage-review\ndescription: 检查已授权文件\n---\n先扫描，然后汇总。"
    private fun zip(vararg files: Pair<String, String>): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { z -> files.forEach { (path, text) -> z.putNextEntry(ZipEntry(path)); z.write(text.toByteArray()); z.closeEntry() } }
    }.toByteArray()
    @Test fun plainMarkdownStartsDisabled() {
        val s = SkillPackages.import(basic.toByteArray()); assertEquals("storage-review", s.name); assertFalse(s.enabled)
    }
    @Test fun foldedDescriptionAndReferencesArePreserved() {
        val s = SkillPackages.import(zip("storage-review/SKILL.md" to basic.replace("description: 检查已授权文件", "description: >-\n  检查\n  已授权文件"), "storage-review/references/rules.md" to "请保留照片"))
        assertEquals("检查 已授权文件", s.description); assertEquals("请保留照片", s.files["references/rules.md"])
    }
    @Test fun archiveTraversalRejected() { expectFailure { SkillPackages.import(zip("SKILL.md" to basic, "../evil.sh" to "echo bad")) } }
    @Test fun windowsAbsolutePathRejected() { expectFailure { SkillPackages.import(zip("SKILL.md" to basic, "C:/evil.txt" to "bad")) } }
    @Test fun multipleSkillsAreNotSilentlyMerged() { expectFailure { SkillPackages.import(zip("a/SKILL.md" to basic, "b/SKILL.md" to basic)) } }
    @Test fun parentDirectoryMustMatchName() { expectFailure { SkillPackages.import(zip("wrong/SKILL.md" to basic)) } }
    @Test fun expansionBombIsBounded() { expectFailure { SkillPackages.import(zip("SKILL.md" to basic, "large.txt" to "a".repeat(SkillPackages.MAX_FILE_BYTES + 1))) } }
    @Test fun directoryPayloadCannotBypassExpandedSizeLimits() { expectFailure { SkillPackages.import(zip("SKILL.md" to basic, "payload/" to "a".repeat(SkillPackages.MAX_FILE_BYTES + 1))) } }
    @Test fun binaryResourcesAreExplicitlyRejected() { expectFailure { SkillPackages.import(zip("SKILL.md" to basic, "asset.bin" to "\u0000data")) } }
    @Test fun duplicateMetadataRejected() { expectFailure { SkillPackages.import(basic.replace("name: storage-review", "name: storage-review\nname: other").toByteArray()) } }
    @Test fun invalidUtf8Rejected() { expectFailure { SkillPackages.import(byteArrayOf(0xc3.toByte(), 0x28)) } }
    @Test fun scriptsRemainTextWithoutExecution() {
        val s = SkillPackages.import(zip("SKILL.md" to basic, "scripts/test.sh" to "rm -rf /")); assertEquals("rm -rf /", s.files["scripts/test.sh"]); assertFalse(s.enabled)
    }
    @Test fun permissionsFieldParsedProperly() {
        val md = "---\nname: my-skill\ndescription: 测试权限解析\npermissions: [storage, terminal, memory]\n---\n内容"
        val s = SkillPackages.import(md.toByteArray())
        assertEquals("my-skill", s.name)
        assertEquals(listOf("storage", "terminal", "memory"), s.permissions)
    }
    private fun expectFailure(block: () -> Unit) { try { block(); fail("expected rejection") } catch (_: IllegalArgumentException) { } catch (_: IllegalStateException) { } catch (_: java.nio.charset.CharacterCodingException) { } }
}
