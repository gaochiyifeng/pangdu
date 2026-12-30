package cn.pocket.assistant

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.AtomicFile
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** User-selected images stay on this device and are never attached to a model request. */
internal class ModelCharacters(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("model_characters", Context.MODE_PRIVATE)
    val labels = linkedMapOf("codex" to "Codex · 晶翼", "claude" to "Claude · Fable", "gemini" to "Gemini · Xenon")
    private val images = mutableStateMapOf<String, ImageBitmap>()
    var enabled by mutableStateOf(prefs.getBoolean("enabled", false))
        private set
    var loading by mutableStateOf(true)
        private set

    private fun file(id: String): File {
        require(id in labels)
        return File(app.noBackupFilesDir, "model-role-$id.png")
    }
    fun display(id: String?): ImageBitmap? = if (enabled && id != null) images[id] else null
    fun preview(id: String) = images[id]
    fun toggle(value: Boolean) {
        enabled = value
        prefs.edit().putBoolean("enabled", value).apply()
    }
    suspend fun load() {
        val existing = withContext(Dispatchers.IO) {
            labels.keys.mapNotNull { key ->
                val source = file(key)
                if (!source.exists()) null else runCatching {
                    key to ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)).asImageBitmap()
                }.getOrNull()
            }
        }
        images.putAll(existing)
        loading = false
    }

    suspend fun replace(id: String, uri: android.net.Uri?) {
        val image = withContext(Dispatchers.IO) {
            val dest = AtomicFile(file(id))
            if (uri == null) {
                dest.delete()
                check(!file(id).exists())
                null
            } else {
                val original = ImageDecoder.createSource(app.contentResolver, uri)
                val bitmap = ImageDecoder.decodeBitmap(original) { decoder, info, _ ->
                    val largest = maxOf(info.size.width, info.size.height)
                    if (largest > 768) {
                        val scale = 768f / largest
                        decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1),
                            (info.size.height * scale).toInt().coerceAtLeast(1))
                    }
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
                val stream = dest.startWrite()
                try {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
                    dest.finishWrite(stream)
                } catch (error: Throwable) {
                    dest.failWrite(stream)
                    throw error
                }
                bitmap.asImageBitmap()
            }
        }
        if (image == null) images.remove(id) else images[id] = image
    }
}

@Composable
internal fun ModelCharacterSettings(characters: ModelCharacters) {
    var selected by rememberSaveable { mutableStateOf("codex") }
    var importing by rememberSaveable { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun save(id: String, uri: android.net.Uri?) {
        saving = true
        error = ""
        scope.launch {
            try { characters.replace(id, uri) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { error = "未能更新图片，请检查图片或可用空间。" }
            finally { saving = false }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val id = importing
        importing = null
        if (id != null && uri != null) save(id, uri)
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("随模型切换 AI 娘", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Switch(checked = characters.enabled, onCheckedChange = characters::toggle)
        }
        Text("为每个模型选择一张自己的图片，开启后用作欢迎图和回复头像。图片仅保存在这台手机上。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            characters.labels.forEach { (key, name) ->
                FilterChip(selected == key, onClick = { selected = key }, modifier = Modifier.weight(1f),
                    label = { Text(name.substringBefore(" ·"), fontSize = 12.sp, maxLines = 1) })
            }
        }
        val preview = characters.preview(selected)
        Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (preview != null) Image(preview, null, Modifier.fillMaxWidth().height(245.dp), contentScale = ContentScale.Fit)
                else Icon(Icons.Outlined.AddPhotoAlternate, null, Modifier.padding(36.dp).size(54.dp), tint = MaterialTheme.colorScheme.primary)
                Text(characters.labels.getValue(selected), style = MaterialTheme.typography.titleMedium)
            }
        }
        if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
        Button(onClick = { importing = selected; picker.launch(arrayOf("image/*")) },
            enabled = !saving && !characters.loading, modifier = Modifier.fillMaxWidth()) {
            Text(if (saving) "正在保存…" else if (preview != null) "更换图片" else "选择本机图片")
        }
        if (preview != null) TextButton(onClick = { save(selected, null) }, enabled = !saving, modifier = Modifier.fillMaxWidth()) {
            Text("恢复默认头像")
        }
    }
}
