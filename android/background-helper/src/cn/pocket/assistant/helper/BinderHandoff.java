/*
 * Binder-via-provider handoff adapted from Mika 188ffe4205d860775b0e8cf6d1ecec9465fe33e8.
 * Copyright 2026 wangzan101. Apache-2.0; see LICENSE and NOTICE.
 * Pangdu: standalone Java helper, pinned installation digest, bounded JSON operations,
 * read-only SharedMemory responses; no arbitrary shell command or permission restoration.
 */
package cn.pocket.assistant.helper;

import android.content.AttributionSource;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.ProviderInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.Process;
import android.os.RemoteException;
import android.os.SharedMemory;
import android.system.OsConstants;
import android.util.AtomicFile;
import cn.pocket.assistant.background.BackgroundBinderContract;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.function.Function;

final class BinderHandoff {
    private final Context context;
    private final JSONObject config;
    private final File configFile;
    private final int appUid;
    private final String appPackage;
    private final String appApk;
    private final HandlerThread workerThread = new HandlerThread("PangduBinderHandoff");
    private final Handler worker;
    private final Function<JSONObject, JSONObject> execute;
    private final Runnable onAppDied;
    private final IBinder service = new RestrictedService();
    private IBinder appToken;
    private volatile boolean connected;
    private volatile String error = "handoff_pending";

    BinderHandoff(Context context, JSONObject config, String path,
                  Function<JSONObject, JSONObject> execute, Runnable onAppDied) throws Exception {
        this.context = context; this.config = config; this.configFile = new File(path);
        this.execute = execute; this.onAppDied = onAppDied;
        this.appUid = config.getInt("appUid"); this.appPackage = config.getString("appPackage"); this.appApk = config.getString("appApk");
        String base = "/data/local/tmp/pangdu-background-" + appUid;
        if (config.getInt("version") != 2 || !appPackage.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+") ||
            !path.equals(base + "/bridge.json") || !config.getString("helperJar").equals(base + "/helper.jar") ||
            !config.getString("helperJar").equals(System.getProperty("java.class.path")) ||
            !config.getString("handoffNonce").matches("[A-Za-z0-9_-]{43}") ||
            !config.getString("appApkSha256").matches("[a-f0-9]{64}")) throw new SecurityException("Invalid Binder activation identity.");
        workerThread.start(); worker = new Handler(workerThread.getLooper());
    }

    void start() { worker.post(new Runnable() {
        @Override public void run() {
            if (!connected) deliver();
            worker.postDelayed(this, 1500);
        }
    }); }
    boolean connected() { return connected; }
    String error() { return error; }

    private void deliver() {
        Object manager = null; IBinder holderToken = new Binder(); boolean acquired = false;
        String authority = appPackage + ".background.helper";
        try {
            ApplicationInfo installed = context.getPackageManager().getApplicationInfo(appPackage, 0);
            // Respect a user force-stop: only reconnect after the app is explicitly started again.
            if ((installed.flags & ApplicationInfo.FLAG_STOPPED) != 0) { error = "app_force_stopped"; return; }
            if (installed.uid != appUid || !appApk.equals(installed.sourceDir) ||
                !constantEquals(config.getString("appApkSha256"), digest(new File(appApk)))) {
                error = "app_install_changed"; return;
            }
            manager = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
            Object holder = manager.getClass().getMethod("getContentProviderExternal", String.class, int.class, IBinder.class, String.class)
                .invoke(manager, authority, appUid / 100000, holderToken, "PangduBackgroundHelper");
            if (holder == null) { error = "provider_unavailable"; return; }
            acquired = true;
            ProviderInfo info = (ProviderInfo) holder.getClass().getField("info").get(holder);
            if (info == null || !appPackage.equals(info.packageName) || info.applicationInfo.uid != appUid) {
                error = "provider_identity_mismatch"; return;
            }
            Object provider = holder.getClass().getField("provider").get(holder);
            Bundle extras = new Bundle();
            extras.putBinder("binder", service); extras.putString("nonce", config.getString("handoffNonce"));
            extras.putInt("uid", Process.myUid()); extras.putInt("pid", Process.myPid());
            extras.putString("appApk", appApk); extras.putString("helperCode", System.getProperty("java.class.path"));
            Method call = null;
            for (Method candidate : provider.getClass().getMethods()) {
                if (candidate.getName().equals("call") && candidate.getParameterTypes().length == 5 &&
                    candidate.getParameterTypes()[0] == AttributionSource.class) { call = candidate; break; }
            }
            if (call == null) { error = "provider_call_unsupported"; return; }
            AttributionSource caller = new AttributionSource.Builder(Process.myUid()).setPackageName("com.android.shell").build();
            Bundle reply = (Bundle) call.invoke(provider, caller, authority, BackgroundBinderContract.ATTACH, null, extras);
            if (reply == null || !reply.getBoolean("accepted")) {
                error = reply == null ? "handoff_rejected" : reply.getString("reason", "handoff_rejected"); return;
            }
            String next = reply.getString("nextNonce"); IBinder life = reply.getBinder("appToken");
            if (life == null || next == null || !next.matches("[A-Za-z0-9_-]{43}")) { error = "handoff_response_invalid"; return; }
            persistNonce(next);
            appToken = life;
            life.linkToDeath(() -> worker.post(() -> {
                if (appToken != life) return;
                appToken = null; connected = false; error = "app_disconnected"; onAppDied.run();
            }), 0);
            connected = true; error = "";
        } catch (Exception ignored) { error = "handoff_unavailable"; }
        finally {
            if (acquired && manager != null) try {
                manager.getClass().getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class)
                    .invoke(manager, authority, holderToken, appUid / 100000);
            } catch (Exception ignored) { }
        }
    }

    private void persistNonce(String nonce) throws Exception {
        AtomicFile file = new AtomicFile(configFile); FileOutputStream output = null;
        try {
            output = file.startWrite(); config.put("handoffNonce", nonce);
            output.write(config.toString().getBytes(StandardCharsets.UTF_8)); file.finishWrite(output);
        } catch (Exception error) { if (output != null) file.failWrite(output); throw error; }
    }

    private final class RestrictedService extends Binder {
        RestrictedService() { attachInterface(null, BackgroundBinderContract.DESCRIPTOR); }
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (Binder.getCallingUid() != appUid) throw new SecurityException("Caller is not the activated application.");
            if (code == INTERFACE_TRANSACTION) { reply.writeString(BackgroundBinderContract.DESCRIPTOR); return true; }
            if (code != BackgroundBinderContract.IDENTITY && code != BackgroundBinderContract.REQUEST) return super.onTransact(code, data, reply, flags);
            data.enforceInterface(BackgroundBinderContract.DESCRIPTOR);
            if (code == BackgroundBinderContract.IDENTITY) {
                data.enforceNoDataAvail(); reply.writeNoException(); reply.writeIntArray(new int[]{Process.myUid(), Process.myPid()}); return true;
            }
            String raw = data.readString(); data.enforceNoDataAvail();
            if (raw == null || raw.getBytes(StandardCharsets.UTF_8).length > BackgroundBinderContract.MAX_REQUEST_BYTES)
                throw new IllegalArgumentException("Request exceeds restricted bridge limit.");
            try {
                byte[] result = execute.apply(new JSONObject(raw)).toString().getBytes(StandardCharsets.UTF_8);
                if (result.length < 1 || result.length > BackgroundBinderContract.MAX_RESPONSE_BYTES) throw new IllegalStateException("Response exceeds limit.");
                try (SharedMemory memory = SharedMemory.create("pangdu-background-response", result.length)) {
                    ByteBuffer buffer = memory.mapReadWrite();
                    try { buffer.put(result); } finally { SharedMemory.unmap(buffer); }
                    if (!memory.setProtect(OsConstants.PROT_READ)) throw new SecurityException("Read-only memory protection unavailable.");
                    reply.writeNoException(); reply.writeTypedObject(memory, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                }
                return true;
            } catch (Exception error) { throw new RemoteException("Restricted helper response unavailable."); }
        }
    }

    private static boolean constantEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
    private static String digest(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (FileInputStream input = new FileInputStream(file)) {
            byte[] bytes = new byte[64 * 1024]; int count;
            while ((count = input.read(bytes)) != -1) digest.update(bytes, 0, count);
        }
        StringBuilder hex = new StringBuilder(); for (byte b : digest.digest()) hex.append(String.format("%02x", b & 255)); return hex.toString();
    }
}
