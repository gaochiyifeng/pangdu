package cn.pocket.assistant.pet

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject

object PetAssets {
    fun directory(context: Context) = File(context.noBackupFilesDir, "pet3d").apply { mkdirs() }
    fun modelFile(context: Context) = File(directory(context), "pet.glb")
    fun readLimited(input: InputStream, limit: Int): ByteArray = input.use {
        val output = ByteArrayOutputStream(); val buffer = ByteArray(16384)
        while (true) { val n = it.read(buffer); if (n < 0) break; require(output.size() + n <= limit) { "文件超过允许大小。" }; output.write(buffer, 0, n) }
        output.toByteArray()
    }
    fun saveModel(context: Context, bytes: ByteArray, label: String): GlbInfo {
        val info = GlbValidator.validate(bytes)
        checkTextures(bytes)
        val atomic = AtomicFile(modelFile(context)); val stream = atomic.startWrite()
        try { stream.write(bytes); atomic.finishWrite(stream) } catch (e: Exception) { atomic.failWrite(stream); throw e }
        PetPreferences(context).apply { useCustom = true; modelName = label }
        return info
    }
    private fun checkTextures(bytes: ByteArray) {
        val jsonLength = ByteBuffer.wrap(bytes, 12, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val json = JSONObject(String(bytes, 20, jsonLength, Charsets.UTF_8).trimEnd('\u0000', ' '))
        val images = json.optJSONArray("images") ?: return
        val views = json.optJSONArray("bufferViews") ?: error("模型贴图数据不存在。")
        var totalPixels = 0L
        for (i in 0 until images.length()) {
            val viewIndex = images.getJSONObject(i).optInt("bufferView", -1)
            require(viewIndex in 0 until views.length()) { "模型贴图引用无效。" }
            val view = views.getJSONObject(viewIndex)
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 28 + jsonLength + view.optInt("byteOffset", 0), view.getInt("byteLength"), options)
            require(options.outWidth in 1..4096 && options.outHeight in 1..4096) { "模型贴图需为 PNG/JPEG/WebP，且不超过 4096 像素。" }
            totalPixels += options.outWidth.toLong() * options.outHeight
        }
        require(totalPixels <= 64_000_000) { "贴图总量过大，请在上游降低贴图分辨率。" }
    }
    fun importModel(context: Context, uri: Uri): GlbInfo {
        val bytes = readLimited(context.contentResolver.openInputStream(uri) ?: error("无法读取选择的文件。"), GlbValidator.MAX_BYTES)
        return saveModel(context, bytes, "我的 3D 胖嘟")
    }
    fun stageReferences(context: Context, uris: List<Uri>): List<File> {
        require(uris.size in 1..4) { "这个生成接口支持 1–4 张图片。" }
        return uris.mapIndexed { index, uri ->
            val bytes = readLimited(context.contentResolver.openInputStream(uri) ?: error("无法读取图片。"), 10 * 1024 * 1024)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            require(bounds.outWidth in 32..24000 && bounds.outHeight in 32..24000) { "图片尺寸不支持。" }
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1600) sample *= 2
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: error("图片解码失败。")
            val file = File(directory(context), "reference-$index.jpg")
            try { file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) } } finally { bitmap.recycle() }
            file
        }
    }
}
