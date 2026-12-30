package cn.pocket.assistant.pet

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class GlbInfo(val animationCount: Int, val meshCount: Int)

object GlbValidator {
    const val MAX_BYTES = 40 * 1024 * 1024
    fun validate(bytes: ByteArray, requireAnimation: Boolean = true): GlbInfo {
        require(bytes.size in 20..MAX_BYTES) { "GLB 文件应小于 40 MB。" }
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(header.int == 0x46546C67 && header.int == 2 && header.int == bytes.size) { "需要标准 GLB 2.0 文件。" }
        val jsonLength = header.int
        require(header.int == 0x4E4F534A && jsonLength > 1 && jsonLength <= bytes.size - 20 && jsonLength <= 4 * 1024 * 1024) { "GLB 描述数据不完整。" }
        val description = String(bytes, 20, jsonLength, Charsets.UTF_8).trimEnd('\u0000', ' ')
        checkJsonDepth(description)
        val json = JSONObject(description)
        require(json.optJSONObject("asset")?.optString("version") == "2.0") { "模型格式版本不支持。" }
        val binStart = 20 + jsonLength
        require(binStart + 8 <= bytes.size) { "GLB 缺少嵌入的网格数据。" }
        val binHeader = ByteBuffer.wrap(bytes, binStart, 8).order(ByteOrder.LITTLE_ENDIAN)
        val binaryLength = binHeader.int
        require(binHeader.int == 0x004E4942 && binaryLength >= 0 && binaryLength == bytes.size - binStart - 8) { "GLB 二进制数据长度不正确。" }
        val buffers = json.optJSONArray("buffers") ?: error("GLB 缺少缓冲区。")
        require(buffers.length() == 1 && buffers.getJSONObject(0).optLong("byteLength", -1) in 0..binaryLength.toLong()) { "GLB 缓冲区描述无效。" }
        val views = json.optJSONArray("bufferViews")
        for (i in 0 until (views?.length() ?: 0)) {
            val view = views!!.getJSONObject(i)
            val offset = view.optLong("byteOffset", 0); val length = view.optLong("byteLength", -1)
            require(view.optInt("buffer", -1) == 0 && offset in 0..binaryLength.toLong() && length >= 0 && length <= binaryLength - offset) { "GLB 网格或贴图数据越界。" }
        }
        for (group in listOf("buffers", "images")) {
            val items = json.optJSONArray(group) ?: continue
            require(items.length() <= 128) { "模型资源数量过多。" }
            for (i in 0 until items.length()) {
                val entry = items.getJSONObject(i)
                require(!entry.has("uri")) { "请导出自包含 GLB，贴图和数据须嵌入文件，不能引用网址或外部文件。" }
            }
        }
        val extensions = json.optJSONArray("extensionsRequired")
        for (i in 0 until (extensions?.length() ?: 0)) {
            val ext = extensions!!.getString(i)
            require(ext !in setOf("KHR_draco_mesh_compression", "EXT_meshopt_compression", "KHR_texture_basisu")) { "暂不支持压缩模型 $ext，请导出未压缩 GLB。" }
        }
        val accessors = json.optJSONArray("accessors")
        var elements = 0L
        for (i in 0 until (accessors?.length() ?: 0)) {
            val count = accessors!!.getJSONObject(i).optLong("count", 0)
            require(count in 0..1_000_000) { "模型元素过多，不适合手机桌面。" }
            elements += count
        }
        require(elements <= 5_000_000) { "请降低模型面数后导入。" }
        val meshes = json.optJSONArray("meshes")?.length() ?: 0
        val animations = json.optJSONArray("animations")?.length() ?: 0
        require(meshes in 1..500) { "文件缺少可显示的网格，或网格过多。" }
        if (requireAnimation) require(animations > 0) { "这个 GLB 没有动画。请导出包含骨骼及走路动作的完整 GLB。" }
        val clips = json.optJSONArray("animations")
        for (i in 0 until animations) {
            val clip = clips!!.getJSONObject(i)
            require((clip.optJSONArray("channels")?.length() ?: 0) > 0 && (clip.optJSONArray("samplers")?.length() ?: 0) > 0) { "动画片段缺少关键帧或动作轨道。" }
        }
        val nodes = json.optJSONArray("nodes")
        if (nodes != null) {
            require(nodes.length() <= 2000) { "模型节点过多，请简化后导入。" }
            val marks = IntArray(nodes.length())
            fun visit(index: Int, depth: Int) {
                require(index in marks.indices && depth <= 64) { "模型层级过深或节点引用无效。" }
                require(marks[index] != 1) { "模型存在循环层级，不能加载。" }
                if (marks[index] == 2) return
                marks[index] = 1
                val children = nodes.getJSONObject(index).optJSONArray("children")
                for (j in 0 until (children?.length() ?: 0)) visit(children!!.getInt(j), depth + 1)
                marks[index] = 2
            }
            for (i in marks.indices) visit(i, 0)
        }
        return GlbInfo(animations, meshes)
    }
    private fun checkJsonDepth(value: String) {
        var depth = 0; var quoted = false; var escaped = false
        for (char in value) {
            if (quoted) {
                if (escaped) escaped = false
                else if (char == '\\') escaped = true
                else if (char == '"') quoted = false
            } else when (char) {
                '"' -> quoted = true
                '{', '[' -> { depth++; require(depth <= 64) { "GLB 描述层级过深。" } }
                '}', ']' -> { depth--; require(depth >= 0) { "GLB 描述格式无效。" } }
            }
        }
        require(depth == 0 && !quoted) { "GLB 描述数据不完整。" }
    }
}
