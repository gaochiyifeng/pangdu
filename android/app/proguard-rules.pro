# Fixed-name app_process entry and Shizuku's remotely instantiated Context ctor.
# Mika helper/AIDL/handoff entries are supplied by mika-control-android's consumer
# rules; libsu already retains RootService subclasses and their constructors.
-keep class cn.pocket.assistant.execution.ExecutionAdbMain {
    public static void main(java.lang.String[]);
}
-keep class cn.pocket.assistant.execution.ExecutionUserService {
    public <init>(android.content.Context);
}

# Vosk registers these direct-mapping C symbol names via Native.register().
-keep class org.vosk.LibVosk {
    native <methods>;
}
# JNA NativeMappedConverter creates pointer wrappers with a public no-arg ctor.
-keepclassmembers class * implements com.sun.jna.NativeMapped {
    public <init>();
}

# JNA 5.18.1 native/dispatch.c: Native.initIDs() resolves this exact JNI ABI.
# Keep only its named boundary, not every class/member in the JNA package.
# https://github.com/java-native-access/jna/blob/5.18.1/native/dispatch.c
# Native.getWindowHandle0(Component) belongs exclusively to the unused desktop
# AWT/JAWT window branch (Native.java:335-375,2424-2453). Android has no AWT;
# neither app code nor Vosk calls it. Suppress only this absent desktop type.
-dontwarn java.awt.Component
-keep class com.sun.jna.Native {
    native <methods>;
    static void dispose();
    static com.sun.jna.NativeMapped fromNative(java.lang.Class, java.lang.Object);
    static com.sun.jna.NativeMapped fromNative(java.lang.reflect.Method, java.lang.Object);
    static java.lang.Class nativeType(java.lang.Class);
    static java.lang.Object toNative(com.sun.jna.ToNativeConverter, java.lang.Object);
    static java.lang.Object fromNative(com.sun.jna.FromNativeConverter, java.lang.Object, java.lang.reflect.Method);
    static com.sun.jna.Callback$UncaughtExceptionHandler callbackExceptionHandler;
}
-keep class com.sun.jna.Pointer {
    public <init>(long);
    long peer;
}
-keep class com.sun.jna.Structure {
    com.sun.jna.Pointer getTypeInfo();
    static com.sun.jna.Structure newInstance(java.lang.Class, long);
    void autoRead();
    void autoWrite();
    com.sun.jna.Pointer memory;
    long typeInfo;
}
-keep interface com.sun.jna.Structure$ByValue
-keep interface com.sun.jna.Callback
-keep class com.sun.jna.CallbackReference$AttachOptions {
    <init>();
    public <fields>;
}
-keep class com.sun.jna.CallbackReference {
    static com.sun.jna.Callback getCallback(java.lang.Class, com.sun.jna.Pointer, boolean);
    static com.sun.jna.Pointer getFunctionPointer(com.sun.jna.Callback, boolean);
    static com.sun.jna.Pointer getNativeString(java.lang.Object, boolean);
    static java.lang.ThreadGroup initializeThread(com.sun.jna.Callback, com.sun.jna.CallbackReference$AttachOptions);
}
-keep class com.sun.jna.WString {
    public <init>(java.lang.String);
}
-keep interface com.sun.jna.NativeMapped {
    java.lang.Object toNative();
}
-keep class com.sun.jna.IntegerType {
    long value;
}
-keep class com.sun.jna.PointerType {
    com.sun.jna.Pointer pointer;
}
-keep class com.sun.jna.JNIEnv
-keep interface com.sun.jna.Native$ffi_callback {
    void invoke(long, long, long);
}
-keep interface com.sun.jna.FromNativeConverter {
    java.lang.Class nativeType();
}
-keep interface com.sun.jna.ToNativeConverter
-keep class com.sun.jna.Structure$FFIType$FFITypes {
    static com.sun.jna.Pointer ffi_type_*;
}
# Klass performs reflective construction of package-private JNA structures.
# Moving/inlining it into another package changes Java access checks.
-keep class com.sun.jna.Klass {
    static java.lang.Object newInstance(java.lang.Class);
}
# Structure reflection reads public field names/order and constructor signatures.
# R8 full mode drops annotations from a class that has only kept members.
# JNA reads @FieldOrder from the concrete Structure class at runtime; keeping
# just its public fields left FFIType's four names missing during Vosk startup.
# Preserve this annotation and only the Structure classes that actually use it.
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-keep,allowoptimization @interface com.sun.jna.Structure$FieldOrder {
    java.lang.String[] value();
}
-keep,allowoptimization @com.sun.jna.Structure$FieldOrder class * extends com.sun.jna.Structure
-keepclassmembers class * extends com.sun.jna.Structure {
    public <fields>;
    public <init>();
    public <init>(com.sun.jna.Pointer);
}
# native/callback.c exception dispatch and dispatch.h's ThrowNew error type.
-keep interface com.sun.jna.Callback$UncaughtExceptionHandler {
    void uncaughtException(com.sun.jna.Callback, java.lang.Throwable);
}
-keep class com.sun.jna.LastErrorException {
    public <init>(java.lang.String);
}

# JSch dynamically loads KEX/cipher/signature providers via Class.forName().
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**

# SPAKE2 uses JNI RegisterNatives with this exact class and native method table.
-keep class io.github.muntashirakon.crypto.spake2.Spake2Context {
    native <methods>;
}

# Native 60FPS Flutter/PangduStream viewer embedding rules for signed Release APKs
-keep class io.flutter.** { *; }
-dontwarn io.flutter.**
-keep class cn.pocket.assistant.NativeViewerActivity { *; }
-keep class cn.pocket.assistant.ViewerEngine { *; }
-keep class cn.pocket.assistant.ViewerSurface { *; }
-keep class cn.pocket.assistant.ViewerAudio { *; }
-keep class cn.pocket.assistant.ViewerRelaunchActivity { *; }

# Small stable production entrypoints exercised by the separate release smoke

# APK. Implementations may still be optimized; no debug implementation is used.
-keep,allowoptimization class com.wangzan101.mika.cap.phone.a11y.PhoneOcr {
    public static final com.wangzan101.mika.cap.phone.a11y.PhoneOcr INSTANCE;
    public java.lang.Object read(android.graphics.Bitmap, kotlin.coroutines.Continuation);
}
-keep,allowoptimization class com.wangzan101.mika.core.uistate.VisibleTextLine {
    public java.lang.String getText();
}
-keep,allowoptimization class cn.pocket.assistant.updates.UpdateClient {
    public <init>(android.content.Context);
    public java.lang.Object check(java.lang.String, kotlin.coroutines.Continuation);
}
-keep,allowoptimization class cn.pocket.assistant.updates.UpdateCheck {
    public cn.pocket.assistant.updates.UpdateManifest getManifest();
}
-keep,allowoptimization class cn.pocket.assistant.updates.UpdateManifest {
    public org.json.JSONObject toJson();
}

# Existing artifact consumer rules cover MLKit registrars/JNI, Conscrypt,
# Shizuku Parcelable metadata and kotlinx.serialization. No broad BC/Google/
# Mika keep or global dontwarn is needed for the app's referenced entrypoints.

# Release crypto smoke calls the actual fresh credential branch and libadb TLS
# initialization without touching saved keys or opening a connection. Preserve
# only these boundaries; crypto implementations remain eligible for R8 pruning.
-keep,allowoptimization class cn.pocket.assistant.execution.WirelessAdbCredentials {
    public static final cn.pocket.assistant.execution.WirelessAdbCredentials INSTANCE;
    public kotlin.Pair generate();
}
-keep,allowoptimization class io.github.muntashirakon.adb.KeyPair {
    public <init>(java.security.PrivateKey, java.security.cert.Certificate);
}
-keep,allowoptimization class io.github.muntashirakon.adb.SslUtils {
    static javax.net.ssl.SSLContext sslContext;
    static boolean customConscrypt;
    public static javax.net.ssl.SSLContext getSslContext(io.github.muntashirakon.adb.KeyPair);
}
-keepclassmembers,allowoptimization class io.github.muntashirakon.crypto.spake2.Spake2Context {
    public <init>(io.github.muntashirakon.crypto.spake2.Spake2Role, byte[], byte[]);
    public byte[] generateMessage(byte[]);
    public byte[] processMessage(byte[]);
    public void destroy();
}
-keep,allowoptimization enum io.github.muntashirakon.crypto.spake2.Spake2Role {
    public static final io.github.muntashirakon.crypto.spake2.Spake2Role Alice;
    public static final io.github.muntashirakon.crypto.spake2.Spake2Role Bob;
}
