/*
 * Pangdu restricted offscreen-display proof of concept.
 * Display-context compatibility follows Mika f35ee9e75070cdc9617c5020230c30eef69029c3
 * and Android public/hidden APIs. See NOTICE for attribution and limitations.
 */
package cn.pocket.assistant.helper;

import android.app.ActivityOptions;
import android.app.KeyguardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Base64;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class HelperMain {
    private final Context context;
    private final DisplayManager displays;
    private final Handler main;
    private final HandlerThread frames = new HandlerThread("PangduOffscreenFrames");
    private final int appUid;
    private final int userId;
    private final String token;
    private final String socketName;
    private final Set<String> allowedPackages = new HashSet<>();
    private final Object frameLock = new Object();
    private VirtualDisplay display;
    private volatile ImageReader reader;
    private Bitmap latest;
    private volatile long capturedAt;
    private volatile long lastRequest = SystemClock.elapsedRealtime();
    private int width, height;
    private String targetPackage;
    private int targetUid = -1;
    private LocalServerSocket server;
    private BinderHandoff binderHandoff;

    public static void main(String[] args) throws Exception {
        if (Process.myUid() != 2000) throw new SecurityException("Start through user-authorized ADB shell; root is not supported.");
        if (Build.VERSION.SDK_INT < 34) throw new IllegalStateException("Android 14 or newer is required.");
        if (args.length != 1) throw new IllegalArgumentException("Expected protected activation-config path.");
        Looper.prepareMainLooper();
        JSONObject config = readConfig(args[0]);
        final HelperMain helper = new HelperMain(config);
        helper.binderHandoff = new BinderHandoff(helper.context, config, args[0], helper::executeRequest,
            () -> helper.main.post(helper::release));
        helper.server = new LocalServerSocket(helper.socketName);
        Runtime.getRuntime().addShutdownHook(new Thread(helper::release));
        new Thread(helper::serve, "PangduRestrictedIPC").start();
        helper.binderHandoff.start();
        helper.main.postDelayed(new Runnable() {
            private final HelperIdlePolicy idle = new HelperIdlePolicy();
            @Override public void run() {
                long now = SystemClock.elapsedRealtime();
                // A connected but idle app keeps its activation. Only an orphaned helper expires.
                if (idle.shouldStop(now, helper.binderHandoff.connected())) {
                    helper.release(); Process.killProcess(Process.myPid());
                } else helper.main.postDelayed(this, 30_000);
            }
        }, 30_000);
        System.out.println("Pangdu restricted helper ready; uid=2000; token omitted.");
        Looper.loop();
    }

    HelperMain(JSONObject config) throws Exception {
        appUid = config.getInt("appUid");
        if (appUid < 10000 || appUid >= 100000) throw new SecurityException("This demo supports an owner-profile application uid only.");
        userId = appUid / 100000;
        token = config.getString("token");
        if (!token.matches("[A-Za-z0-9_-]{43}")) throw new SecurityException("Invalid activation token.");
        socketName = config.getString("socket");
        if (!socketName.equals("pangdu_bg_" + appUid)) throw new SecurityException("Invalid socket name.");
        JSONArray packages = config.getJSONArray("allowedPackages");
        for (int i = 0; i < packages.length(); i++) {
            String name = packages.getString(i);
            if (!name.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")) throw new SecurityException("Invalid package allowlist.");
            allowedPackages.add(name);
        }
        if (allowedPackages.isEmpty() || allowedPackages.size() > 20) throw new SecurityException("Choose 1 to 20 allowed packages.");
        context = ShellContext.create();
        Constructor<DisplayManager> constructor = DisplayManager.class.getDeclaredConstructor(Context.class);
        constructor.setAccessible(true); displays = constructor.newInstance(context);
        main = new Handler(Looper.getMainLooper()); frames.start();
    }

    static JSONObject readConfig(String path) throws Exception {
        File file = new File(path);
        if (file.length() > 16_384) throw new SecurityException("Activation config too large.");
        try (InputStream input = new FileInputStream(file)) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(); byte[] block = new byte[1024]; int n;
            while ((n = input.read(block)) >= 0) buffer.write(block, 0, n);
            return new JSONObject(buffer.toString("UTF-8"));
        }
    }

    private void serve() {
        while (true) {
            try (LocalSocket socket = server.accept()) {
                socket.setSoTimeout(5_000);
                int uid = socket.getPeerCredentials().getUid();
                // Retained only for explicit ADB smoke tests. App traffic uses the authenticated Binder.
                if (uid != 2000) continue;
                DataInputStream input = new DataInputStream(socket.getInputStream());
                int length = input.readInt();
                if (length <= 0 || length > 16_384) continue;
                byte[] bytes = new byte[length]; input.readFully(bytes);
                JSONObject request = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
                JSONObject response = executeRequest(request);
                byte[] result = response.toString().getBytes(StandardCharsets.UTF_8);
                DataOutputStream output = new DataOutputStream(socket.getOutputStream()); output.writeInt(result.length); output.write(result); output.flush();
            } catch (Exception ignored) { /* No request content or token is written to logs. */ }
        }
    }

    private JSONObject executeRequest(JSONObject request) {
        if (!MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), request.optString("token").getBytes(StandardCharsets.UTF_8)))
            return failure("unauthorized", "Activation token rejected.");
        lastRequest = SystemClock.elapsedRealtime();
        final boolean creating = "create".equals(request.optString("op"));
        final AtomicBoolean expired = new AtomicBoolean(false);
        final AtomicInteger createdId = new AtomicInteger(-1);
        final AtomicReference<VirtualDisplay> createdDisplay = new AtomicReference<>();
        // Runs on the main looper only. Object identity also prevents a recycled display ID from matching.
        final Runnable cleanupExpiredCreate = () -> {
            VirtualDisplay owned = createdDisplay.get();
            if (expired.get() && owned != null && display == owned && createdId.get() > 0 &&
                owned.getDisplay().getDisplayId() == createdId.get()) release();
        };
        FutureTask<JSONObject> work = new FutureTask<>(() -> {
            try {
                JSONObject result = dispatch(request);
                if (creating && result.optBoolean("ok")) {
                    createdId.set(result.optInt("displayId", -1)); createdDisplay.set(display);
                    // Timeout can happen while create() is inside a system call.
                    if (expired.get()) cleanupExpiredCreate.run();
                }
                return result;
            }
            catch (Throwable error) {
                Throwable reason = error instanceof InvocationTargetException && error.getCause() != null ? error.getCause() : error;
                String op = request.optString("op");
                String safeOp = Arrays.asList("status", "create", "launch", "screenshot", "tap", "back", "release", "shutdown").contains(op) ? op : "unsupported";
                if (reason instanceof BridgeFailure) return failure(((BridgeFailure) reason).code, reason.getMessage()).put("requested_operation", safeOp);
                return failure("platform_rejected", reason.getClass().getSimpleName() + ": hidden API or permission unavailable.").put("requested_operation", safeOp);
            }
        });
        main.post(work);
        JSONObject response;
        try { response = work.get(8, TimeUnit.SECONDS); }
        catch (Exception error) {
            expired.set(true); work.cancel(false);
            // Also covers timeout after the callable checked expired but before FutureTask published its result.
            if (creating) main.post(cleanupExpiredCreate);
            response = failure("timeout", "Helper outcome is unknown; do not replay automatically.");
        }
        if ("shutdown".equals(request.optString("op")) && response.optBoolean("ok"))
            main.postDelayed(() -> { release(); Process.killProcess(Process.myPid()); }, 500);
        return response;
    }

    private JSONObject dispatch(JSONObject request) throws Exception {
        if (request.has("expectedDisplayId")) {
            int expected = request.getInt("expectedDisplayId");
            if (expected <= 0 || display == null || display.getDisplay().getDisplayId() != expected)
                throw new BridgeFailure("display_changed", "The expected task display no longer exists; no operation was performed.");
        }
        switch (request.getString("op")) {
            case "status": return status();
            case "create": requireUnlocked(); return create(request);
            case "launch": requireUnlocked(); return launch(request.getString("package"));
            case "screenshot": requireUnlocked(); return screenshot();
            case "tap": requireUnlocked(); return tap(request.getDouble("x"), request.getDouble("y"));
            case "back": requireUnlocked();
                if (!request.has("expectedDisplayId")) throw new BridgeFailure("display_required", "Back requires this task's display identity.");
                return back();
            case "release": release(); return ok().put("released", true);
            case "shutdown": release(); return ok().put("stopped", true);
            default: throw new BridgeFailure("unsupported_operation", "Only status/create/launch/screenshot/tap/back/release/shutdown are available.");
        }
    }

    private JSONObject status() throws Exception {
        boolean isolation = hasField(DisplayManager.class, "VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED") && hasField(Display.class, "FLAG_STEAL_TOP_FOCUS_DISABLED");
        return ok().put("uid", Process.myUid()).put("sdk", Build.VERSION.SDK_INT).put("focusIsolationSupported", isolation)
            .put("primaryTopPackage", primaryTop())
            .put("displayId", display == null ? -1 : display.getDisplay().getDisplayId()).put("width", width).put("height", height)
            .put("targetPackage", targetPackage == null ? JSONObject.NULL : targetPackage).put("allowedPackages", new JSONArray(allowedPackages))
            .put("frameAtElapsedMs", capturedAt).put("implementation", "experimental_adb_offscreen_v2")
            .put("transport", "binder").put("appBound", binderHandoff != null && binderHandoff.connected())
            .put("handoffError", binderHandoff == null ? "handoff_pending" : binderHandoff.error());
    }

    private JSONObject create(JSONObject request) throws Exception {
        if (display != null) throw new BridgeFailure("display_exists", "Release the existing task display first.");
        // Older Android 14/15 images may silently ignore bit 16. Never claim focus isolation from SDK number alone.
        if (!hasField(DisplayManager.class, "VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED") || !hasField(Display.class, "FLAG_STEAL_TOP_FOCUS_DISABLED"))
            throw new BridgeFailure("unsupported_focus_isolation", "This ROM lacks verified non-stealing display focus; the main screen was not touched.");
        width = request.optInt("width", 540); height = request.optInt("height", 960); int dpi = request.optInt("dpi", 240);
        if (width < 320 || width > 1080 || height < 480 || height > 1920 || width * height > 2_073_600 || dpi < 160 || dpi > 480)
            throw new BridgeFailure("invalid_geometry", "Display size or density is outside the demo limits.");
        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
        reader.setOnImageAvailableListener(this::onFrame, new Handler(frames.getLooper()));
        try {
            int flags = 1 | (1 << 3) | (1 << 6) | (1 << 8) | (1 << 10) | (1 << 13) | (1 << 14) | (1 << 16);
            display = displays.createVirtualDisplay("pangdu-offscreen-demo", width, height, dpi, reader.getSurface(), flags);
            if (display == null || display.getDisplay().getDisplayId() <= 0) throw new BridgeFailure("display_rejected", "A separate display was not created.");
            int actual = display.getDisplay().getFlags();
            int required = Display.class.getField("FLAG_OWN_FOCUS").getInt(null) | Display.class.getField("FLAG_STEAL_TOP_FOCUS_DISABLED").getInt(null);
            if ((actual & required) != required) throw new BridgeFailure("focus_isolation_missing", "ROM did not retain independent focus flags.");
            Object wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null);
            int id = display.getDisplay().getDisplayId();
            wm.getClass().getMethod("setDisplayImePolicy", int.class, int.class).invoke(wm, id, 2); // DISPLAY_IME_POLICY_HIDE, never primary-display fallback
            wm.getClass().getMethod("setWindowingMode", int.class, int.class).invoke(wm, id, 1); // fullscreen, this display only
            return status().put("route", "offscreen_virtual_display");
        } catch (Throwable error) { release(); throw error; }
    }

    private void onFrame(ImageReader source) {
        Image image = null;
        try {
            image = source.acquireLatestImage(); if (image == null) return;
            Image.Plane plane = image.getPlanes()[0];
            if (plane.getPixelStride() != 4) return;
            int paddedWidth = plane.getRowStride() / 4;
            Bitmap padded = Bitmap.createBitmap(paddedWidth, image.getHeight(), Bitmap.Config.ARGB_8888);
            padded.copyPixelsFromBuffer(plane.getBuffer().rewind());
            Bitmap frame = Bitmap.createBitmap(padded, 0, 0, image.getWidth(), image.getHeight());
            if (frame != padded) padded.recycle();
            synchronized (frameLock) {
                if (source != reader) { frame.recycle(); return; }
                if (latest != null) latest.recycle(); latest = frame; capturedAt = SystemClock.elapsedRealtime();
            }
        } catch (Exception ignored) { }
        finally { if (image != null) image.close(); }
    }

    private JSONObject launch(String packageName) throws Exception {
        int id = ownDisplay();
        if (!allowedPackages.contains(packageName)) throw new BridgeFailure("package_not_allowed", "This package was not authorized during activation.");
        for (Object task : tasks(0)) {
            if (packageName.equals(packageOf(task, "baseActivity")) || packageName.equals(packageOf(task, "topActivity")))
                throw new BridgeFailure("package_on_primary_display", "Target already has a task on the primary display; it was not moved.");
        }
        Intent intent = context.getPackageManager().getLaunchIntentForPackage(packageName);
        if (intent == null || intent.getComponent() == null) throw new BridgeFailure("no_launcher", "No launchable Activity for this allowed package.");
        String before = primaryTop();
        Object manager = taskManager();
        Method start = method(manager.getClass(), "startActivityAsUser", 12);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Object result = start.invoke(manager, null, "com.android.shell", null, intent, null, null, null, 0, 0, null,
            ActivityOptions.makeBasic().setLaunchDisplayId(id).toBundle(), userId);
        if (((Number) result).intValue() < 0) throw new BridgeFailure("launch_rejected", "Android rejected the launch on the independent display.");
        String after = primaryTop();
        if (!Objects.equals(before, after)) { release(); throw new BridgeFailure("primary_changed", "Primary Activity changed during launch; helper released its display."); }
        targetPackage = packageName;
        targetUid = context.getPackageManager().getApplicationInfo(packageName, 0).uid;
        return status().put("primaryBefore", before).put("primaryAfter", after).put("launchAccepted", true).put("verified", false);
    }

    private JSONObject screenshot() throws Exception {
        int id = ownDisplay();
        ByteArrayOutputStream output = new ByteArrayOutputStream(); long at;
        synchronized (frameLock) {
            if (latest == null) throw new BridgeFailure("no_frame", "No image from the independent display yet.");
            latest.compress(Bitmap.CompressFormat.PNG, 100, output); at = capturedAt;
        }
        if (output.size() > 8_000_000) throw new BridgeFailure("frame_too_large", "Screenshot exceeds IPC size limit.");
        return ok().put("displayId", id).put("width", width).put("height", height).put("capturedAtElapsedMs", at)
            .put("ageMs", SystemClock.elapsedRealtime() - at).put("mime", "image/png").put("pngBase64", Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP));
    }

    private JSONObject tap(double x, double y) throws Exception {
        int id = ownDisplay();
        if (!Double.isFinite(x) || !Double.isFinite(y) || x < 0 || x >= width || y < 0 || y >= height)
            throw new BridgeFailure("invalid_coordinates", "Coordinates must be inside this helper's display.");
        if (targetUid < 0 || targetPackage == null) throw new BridgeFailure("no_target", "Launch an allowed package first.");
        List<?> tasks = tasks(id);
        if (tasks.isEmpty() || !targetPackage.equals(packageOf(tasks.get(0), "topActivity")))
            throw new BridgeFailure("target_changed", "Focused task is not the allowed launched App; no input was injected.");
        String before = primaryTop();
        Object input = Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null);
        Method inject = input.getClass().getMethod("injectInputEvent", InputEvent.class, int.class, int.class);
        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, (float)x, (float)y, 0);
        MotionEvent up = MotionEvent.obtain(now, now + 40, MotionEvent.ACTION_UP, (float)x, (float)y, 0);
        try {
            for (MotionEvent event : new MotionEvent[]{down, up}) {
                event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                InputEvent.class.getMethod("setDisplayId", int.class).invoke(event, id);
                injectToTarget(input, inject, event);
            }
        } finally { down.recycle(); up.recycle(); }
        String after = primaryTop();
        if (!Objects.equals(before, after)) { release(); throw new BridgeFailure("primary_changed", "Primary Activity changed during input; helper released its display."); }
        return ok().put("displayId", id).put("dispatched", true).put("verified", false).put("primaryBefore", before).put("primaryAfter", after);
    }

    private int ownDisplay() throws BridgeFailure {
        if (display == null || display.getDisplay().getDisplayId() <= 0) throw new BridgeFailure("no_display", "Create an independent task display first.");
        return display.getDisplay().getDisplayId();
    }
    /** A fixed BACK key on the owned display only; never HOME, POWER, or an arbitrary key code. */
    private JSONObject back() throws Exception {
        int id = ownDisplay();
        if (targetUid < 0 || targetPackage == null) throw new BridgeFailure("no_target", "Launch an allowed package first.");
        List<?> focused = tasks(id);
        if (focused.isEmpty() || !targetPackage.equals(packageOf(focused.get(0), "topActivity")))
            throw new BridgeFailure("target_changed", "Focused task is not the allowed launched App; no key was injected.");
        String before = primaryTop();
        Object input = Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null);
        Method inject = input.getClass().getMethod("injectInputEvent", InputEvent.class, int.class, int.class);
        long now = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD);
        KeyEvent up = KeyEvent.changeAction(down, KeyEvent.ACTION_UP);
        for (KeyEvent event : new KeyEvent[]{down, up}) {
            InputEvent.class.getMethod("setDisplayId", int.class).invoke(event, id);
            injectToTarget(input, inject, event);
        }
        String after = primaryTop();
        if (!Objects.equals(before, after)) { release(); throw new BridgeFailure("primary_changed", "Primary Activity changed during BACK; helper released its display."); }
        return ok().put("displayId", id).put("dispatched", true).put("verified", false).put("primaryBefore", before).put("primaryAfter", after);
    }
    private void injectToTarget(Object input, Method inject, InputEvent event) throws Exception {
        try {
            if (!Boolean.TRUE.equals(inject.invoke(input, event, 2, targetUid)))
                throw new BridgeFailure("input_rejected", "Selected App input window is not ready or no longer owns the target; no fallback was attempted.");
        } catch (InvocationTargetException error) {
            if (error.getCause() instanceof IllegalArgumentException || error.getCause() instanceof SecurityException)
                throw new BridgeFailure("input_rejected", "Android refused input to the selected App UID, including launch-transition overlays; observe again before another action.");
            throw error;
        }
    }
    private void requireUnlocked() throws BridgeFailure {
        if (context.getSystemService(KeyguardManager.class).isKeyguardLocked()) throw new BridgeFailure("device_locked", "Unlock your phone before running the experimental display helper.");
    }
    private Object taskManager() throws Exception { return Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null); }
    private List<?> tasks(int displayId) throws Exception {
        Object manager = taskManager();
        List<?> all = (List<?>) method(manager.getClass(), "getTasks", 4).invoke(manager, 100, false, false, displayId);
        List<Object> result = new ArrayList<>();
        for (Object task : all) if (task.getClass().getField("displayId").getInt(task) == displayId) result.add(task);
        return result;
    }
    private String primaryTop() throws Exception { List<?> list = tasks(0); return list.isEmpty() ? "" : packageOf(list.get(0), "topActivity"); }
    private static String packageOf(Object task, String field) throws Exception {
        ComponentName component = (ComponentName) task.getClass().getField(field).get(task); return component == null ? "" : component.getPackageName();
    }
    private static Method method(Class<?> owner, String name, int count) throws NoSuchMethodException {
        for (Method method : owner.getMethods()) if (method.getName().equals(name) && method.getParameterTypes().length == count) return method;
        throw new NoSuchMethodException(name);
    }
    private static boolean hasField(Class<?> type, String field) { try { type.getField(field); return true; } catch (Exception error) { return false; } }
    private void release() {
        if (display != null) { try { display.release(); } catch (Exception ignored) {} display = null; }
        synchronized (frameLock) {
            ImageReader old = reader; reader = null;
            if (old != null) { old.setOnImageAvailableListener(null, null); old.close(); }
            if (latest != null) latest.recycle(); latest = null; capturedAt = 0;
        }
        targetPackage = null; targetUid = -1;
    }
    private static JSONObject ok() { try { return new JSONObject().put("ok", true); } catch (Exception impossible) { throw new AssertionError(impossible); } }
    private static JSONObject failure(String code, String message) { try { return new JSONObject().put("ok", false).put("code", code).put("message", message); } catch (Exception impossible) { throw new AssertionError(impossible); } }
    static final class BridgeFailure extends Exception { final String code; BridgeFailure(String code, String message) { super(message); this.code = code; } }
}
