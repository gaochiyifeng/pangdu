package cn.pocket.assistant.device

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Uses public Android APIs without launching an Activity or requiring accessibility. */
internal class BackgroundDeviceTools(private val context: Context) {
    suspend fun execute(name: String, args: JSONObject, authorized: () -> Unit): JSONObject = withContext(Dispatchers.Main.immediate) {
        authorized()
        if (name.startsWith("set_") && context.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
            throw DeviceControlException("device_locked", "手机已锁屏，本次设置操作已停止。")
        if (name.endsWith("volume")) {
            val manager = context.getSystemService(AudioManager::class.java)
            val percent = if (name == "set_volume") {
                val raw = args.getDouble("percent")
                require(raw.isFinite() && raw % 1.0 == 0.0 && raw in 0.0..100.0) { "音量百分比需要是 0–100 的整数。" }
                raw.toInt()
            } else null
            MediaVolumeControl(object : MediaVolumePort {
                override fun read() = MediaVolumeState(manager.getStreamVolume(AudioManager.STREAM_MUSIC),
                    manager.getStreamMinVolume(AudioManager.STREAM_MUSIC), manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC),
                    manager.isStreamMute(AudioManager.STREAM_MUSIC), manager.isVolumeFixed)
                override fun setIndex(index: Int) { manager.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0) }
            }, SystemClock::elapsedRealtime).execute(percent, authorized)
        } else observeTorch(if (name == "set_flashlight") args.getBoolean("enabled") else null, authorized)
    }

    private suspend fun observeTorch(wanted: Boolean?, authorized: () -> Unit): JSONObject {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            throw DeviceControlException("camera_permission_required", "手电筒需要系统相机权限，请在权限设置中开启；不会拍摄照片。")
        val manager = context.getSystemService(CameraManager::class.java)
        val camera = manager.cameraIdList.firstOrNull {
            val characteristics = manager.getCameraCharacteristics(it)
            characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                characteristics.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: throw DeviceControlException("flash_unavailable", "这台设备没有可用的后置闪光灯，不能完成手电筒操作。")
        var observed: Boolean? = null
        var available: Boolean? = null
        val callback = object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                if (cameraId == camera) { observed = enabled; available = true }
            }
            override fun onTorchModeUnavailable(cameraId: String) { if (cameraId == camera) { observed = null; available = false } }
        }
        manager.registerTorchCallback(callback, Handler(Looper.getMainLooper()))
        try {
            val initialDeadline = SystemClock.elapsedRealtime() + 1000
            while (available == null && SystemClock.elapsedRealtime() < initialDeadline) { delay(40); authorized() }
            if (available == false) throw DeviceControlException("flash_busy", "闪光灯当前被相机占用或不可用。")
            val before = observed
            if (wanted != null) {
                authorized()
                manager.setTorchMode(camera, wanted)
                val deadline = SystemClock.elapsedRealtime() + 1800
                while (observed != wanted && available != false && SystemClock.elapsedRealtime() < deadline) { delay(40); authorized() }
            }
            authorized()
            val verified = available == true && observed != null && (wanted == null || observed == wanted)
            return JSONObject().put("ok", verified).put("verified", verified).put("route", "background_android_api")
                .put("camera_id", camera).put("state_before", before ?: JSONObject.NULL)
                .put("enabled", observed ?: JSONObject.NULL).put("requested_enabled", wanted ?: JSONObject.NULL)
                .put("message", if (verified) "已通过系统手电筒状态回调核对。" else "系统未确认手电筒状态，不能认定操作成功。")
        } finally { manager.unregisterTorchCallback(callback) }
    }
}
