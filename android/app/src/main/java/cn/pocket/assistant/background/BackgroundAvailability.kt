package cn.pocket.assistant.background

import org.json.JSONArray
import org.json.JSONObject

/** Presence, installation identity and live Binder connection are separate states. */
data class BackgroundAvailability(
    val configured: Boolean,
    val installationMatches: Boolean,
    val connected: Boolean,
    val code: String,
    val message: String,
    val allowedPackages: Set<String> = emptySet()
) {
    val readyForProbe: Boolean get() = configured && installationMatches && connected
    fun json(): JSONObject = JSONObject().put("configured", configured).put("installation_matches", installationMatches)
        .put("connected", connected).put("ready_for_probe", readyForProbe).put("code", code).put("message", message)
        .put("activation_packages", JSONArray(allowedPackages.toList()))

    companion object {
        internal fun evaluate(config: JSONObject?, uid: Int, packageName: String, apk: String, binderAlive: Boolean): BackgroundAvailability {
            if (config == null) return BackgroundAvailability(false, false, false, "not_activated", "尚未激活：请用电脑完成后台助手激活。")
            if (config.optInt("version") != 2 || !config.optString("token").matches(Regex("[A-Za-z0-9_-]{43}")))
                return BackgroundAvailability(true, false, false, "invalid_activation", "配对资料无效，请重新激活；应用授权仍保留。")
            if (config.optInt("appUid") != uid || config.optString("appPackage") != packageName || config.optString("appApk") != apk)
                return BackgroundAvailability(true, false, false, "invalid_activation", "配对资料属于旧的应用安装；更新或重装后需重新激活，原应用授权仍保留。")
            val packages = config.optJSONArray("allowedPackages")
            val allowed = if (packages == null) emptySet() else (0 until packages.length()).map { packages.optString(it) }
                .filter { it.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")) }.toSet()
            return if (binderAlive) BackgroundAvailability(true, true, true, "connected", "后台助手已连接；系统能力与目标应用将在执行前继续核验。", allowed)
            else BackgroundAvailability(true, true, false, "helper_unavailable", "配对资料已保存，但后台助手未连接；重启手机或助手退出后请重新激活。", allowed)
        }
    }
}
