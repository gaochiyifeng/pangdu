package cn.pocket.assistant.pet

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.net.Uri
import android.util.Log
import android.webkit.*
import java.io.ByteArrayInputStream
import java.io.File
import org.json.JSONObject

/** A local-only 3D renderer. No arbitrary URLs, file access, credentials or JS interface. */
@SuppressLint("SetJavaScriptEnabled")
class PetWebView(context: Context) : WebView(context) {
    private var desiredWalking = false
    private var desiredDirection = 1
    private var desiredActive = true
    private val debugRenderer = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    private var disposed = false
    var onRenderStatus: ((String) -> Unit)? = null
    private val rendererCheck = Runnable { inspectRenderer() }
    init {
        if (debugRenderer) WebView.setWebContentsDebuggingEnabled(true)
        setBackgroundColor(Color.TRANSPARENT)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.setSupportMultipleWindows(false)
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage?): Boolean {
                if (debugRenderer && message != null) Log.d("PangduPet", "${message.messageLevel()} ${message.lineNumber()}: ${message.message().take(500)}")
                return true
            }
        }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse {
                val uri = request?.url ?: return blocked()
                if (uri.scheme != "https" || uri.host != HOST || request.method != "GET") return blocked()
                return try {
                    val path = uri.path.orEmpty()
                    if (path == "/model/pet.glb") {
                        val model = PetAssets.modelFile(context)
                        if (!model.isFile) return blocked()
                        WebResourceResponse("model/gltf-binary", null, model.inputStream())
                    } else if (path.startsWith("/pet3d/") && !path.contains("..") && !path.contains('\\')) {
                        val file = path.removePrefix("/")
                        val mime = when (File(file).extension) {
                            "html" -> "text/html"; "js" -> "application/javascript"; "css" -> "text/css"
                            "txt" -> "text/plain"; else -> return blocked()
                        }
                        WebResourceResponse(mime, "UTF-8", context.assets.open(file))
                    } else blocked()
                } catch (_: Exception) {
                    if (debugRenderer) Log.w("PangduPet", "Local renderer asset unavailable: ${uri.path}")
                    blocked()
                }
            }
            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: android.net.http.SslError?) {
                handler?.cancel()
            }
            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame == true) onRenderStatus?.invoke("3D 页面未能载入，请返回重试。")
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                syncViewport()
                applyMotion()
                setRendering(desiredActive)
                removeCallbacks(rendererCheck)
                postDelayed(rendererCheck, 2500)
            }
        }
        reloadModel()
    }
    fun reloadModel() {
        val custom = PetPreferences(context).useCustom && PetAssets.modelFile(context).isFile
        loadUrl("https://$HOST/pet3d/index.html?custom=${if (custom) 1 else 0}")
        removeCallbacks(rendererCheck)
        postDelayed(rendererCheck, 15_000)
    }
    private fun inspectRenderer() {
        if (disposed) return
        evaluateJavascript("(()=>({pet:window.Pet3D?.info(),state:document.readyState,width:innerWidth,height:innerHeight,hidden:document.hidden,status:document.getElementById('status')?.textContent}))()") { result ->
            if (disposed) return@evaluateJavascript
            if (debugRenderer) Log.d("PangduPet", "Renderer state: $result")
            val state = runCatching { JSONObject(result) }.getOrNull()
            val pet = state?.optJSONObject("pet")
            if (pet?.optBoolean("ready") == true && pet.optInt("frames") > 0) onRenderStatus?.invoke("")
            else if (desiredActive && state?.optBoolean("hidden") != true) onRenderStatus?.invoke("3D 预览暂未绘制，请返回重试；如仍失败，请更新 Android System WebView。")
        }
    }
    fun setMotion(walking: Boolean, direction: Int) {
        if (desiredWalking == walking && desiredDirection == direction) return
        desiredWalking = walking; desiredDirection = direction
        applyMotion()
    }
    private fun applyMotion() { evaluateJavascript("window.Pet3D?.state(${desiredWalking},${if (desiredDirection < 0) -1 else 1})", null) }
    private fun syncViewport() {
        if (!disposed && width > 0 && height > 0) evaluateJavascript("window.Pet3D?.viewport($width,$height)", null)
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        post { syncViewport() }
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); post { syncViewport() } }
    fun setRendering(active: Boolean) {
        desiredActive = active
        evaluateJavascript("window.Pet3D?.active($active)", null)
        if (active) { onResume(); syncViewport() } else onPause()
    }
    fun turn(radians: Float) { evaluateJavascript("window.Pet3D?.turn(${radians.coerceIn(-3.14f, 3.14f)})", null) }
    override fun destroy() { disposed = true; removeCallbacks(rendererCheck); onRenderStatus = null; super.destroy() }
    companion object {
        private const val HOST = "pangdu.local"
        private fun blocked() = WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
    }
}
