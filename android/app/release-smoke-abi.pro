# Exact bytecode entrypoints used by the separate optimized-release smoke APK.
# Application R8 cannot see calls from instrumentation and can inline/remove
# these otherwise live methods. Keep their ABI, while optimizing method bodies.
# This is intentionally active for both ARM64 shipping and x86_64 QA builds,
# so their optimized production code has the same rules. No package-wide keep.
# Recheck these members when changing the smoke tests or test runner versions.

-keep,allowoptimization class androidx.concurrent.futures.CallbackToFutureAdapter {
    com.google.common.util.concurrent.ListenableFuture getFuture(androidx.concurrent.futures.CallbackToFutureAdapter$Resolver);
}

-keep,allowoptimization class androidx.concurrent.futures.CallbackToFutureAdapter$Completer {
    boolean set(java.lang.Object);
    boolean setException(java.lang.Throwable);
}

-keep,allowoptimization class androidx.concurrent.futures.ResolvableFuture {
    void addListener(java.lang.Runnable, java.util.concurrent.Executor);
    boolean cancel(boolean);
    androidx.concurrent.futures.ResolvableFuture create();
    java.lang.Object get();
    java.lang.Object get(long, java.util.concurrent.TimeUnit);
    boolean isCancelled();
    boolean isDone();
    boolean set(java.lang.Object);
    boolean setException(java.lang.Throwable);
}

-keep,allowoptimization class androidx.lifecycle.Lifecycle$State {
    androidx.lifecycle.Lifecycle$State CREATED;
    androidx.lifecycle.Lifecycle$State DESTROYED;
    androidx.lifecycle.Lifecycle$State RESUMED;
    androidx.lifecycle.Lifecycle$State STARTED;
    int ordinal();
    androidx.lifecycle.Lifecycle$State[] values();
}

-keep,allowoptimization class androidx.tracing.Trace {
    void beginSection(java.lang.String);
    void endSection();
    void forceEnableAppTracing();
}

-keep,allowoptimization class cn.pocket.assistant.MainActivity {
    android.view.Window getWindow();
    boolean isFinishing();
}

-keep,allowoptimization class cn.pocket.assistant.device.PhoneAccessibilityService {
    cn.pocket.assistant.device.PhoneAccessibilityService$Companion Companion;
}

-keep,allowoptimization class cn.pocket.assistant.device.PhoneAccessibilityService$Companion {
    cn.pocket.assistant.device.PhoneAccessibilityService getInstance();
}

-keep,allowoptimization class cn.pocket.assistant.execution.BackendStatus {
    boolean getConnected();
    java.lang.String getId();
    java.lang.Integer getUid();
}

-keep,allowoptimization class cn.pocket.assistant.execution.EnhancedExecutionTools {
    cn.pocket.assistant.execution.EnhancedExecutionTools$Companion Companion;
    boolean aiShellAllowed(java.lang.String);
    cn.pocket.assistant.execution.WirelessAdb getAdb();
    cn.pocket.assistant.execution.ExecutionBackends getBackends();
    java.util.List privilegedGrants();
}

-keep,allowoptimization class cn.pocket.assistant.execution.EnhancedExecutionTools$Companion {
    cn.pocket.assistant.execution.EnhancedExecutionTools get(android.content.Context);
}

-keep,allowoptimization class cn.pocket.assistant.execution.ExecutionBackends {
    org.json.JSONObject call(java.lang.String, org.json.JSONObject);
    void disconnect(java.lang.String);
    kotlinx.coroutines.flow.StateFlow getState();
}

-keep,allowoptimization class cn.pocket.assistant.execution.ExecutionHandoffHub {
    cn.pocket.assistant.execution.ExecutionHandoffHub INSTANCE;
    android.os.IBinder getEndpoint();
}

-keep,allowoptimization class cn.pocket.assistant.execution.WirelessAdb {
    java.lang.Object activateFromMika(kotlin.coroutines.Continuation);
}

-keep,allowoptimization class cn.pocket.assistant.execution.WirelessAdbCredentials {
    cn.pocket.assistant.execution.WirelessAdbCredentials INSTANCE;
    kotlin.Pair generate();
}

-keep,allowoptimization class cn.pocket.assistant.mika.PangduPhoneController {
    cn.pocket.assistant.mika.PangduPhoneController$Companion Companion;
    java.lang.Object openSession(java.lang.String, com.wangzan101.mika.core.access.AppAccessPolicy, cn.pocket.assistant.mika.PhoneActionGate, kotlin.coroutines.Continuation);
    void start(com.wangzan101.mika.core.access.AppAccessPolicy);
}

-keep,allowoptimization class cn.pocket.assistant.mika.PangduPhoneController$Companion {
    cn.pocket.assistant.mika.PangduPhoneController get(android.content.Context);
}

-keep,allowoptimization class cn.pocket.assistant.mika.PangduPhoneSession {
    java.lang.Object closeAndJoin(kotlin.coroutines.Continuation);
    com.wangzan101.mika.core.uistate.ScreenPort getScreen();
    java.lang.String getTaskId();
}

-keep,allowoptimization class cn.pocket.assistant.mika.PhoneOperation {
    cn.pocket.assistant.mika.PhoneOperation FOREGROUND;
}

-keep,allowoptimization class cn.pocket.assistant.updates.UpdateCheck {
    cn.pocket.assistant.updates.UpdateManifest getManifest();
}

-keep,allowoptimization class cn.pocket.assistant.updates.UpdateClient {
    <init>(android.content.Context);
    java.lang.Object check(java.lang.String, kotlin.coroutines.Continuation);
}

-keep,allowoptimization class cn.pocket.assistant.updates.UpdateManifest {
    org.json.JSONObject toJson();
}

-keep,allowoptimization class com.google.common.util.concurrent.ListenableFuture {
    void addListener(java.lang.Runnable, java.util.concurrent.Executor);
    boolean cancel(boolean);
    java.lang.Object get();
    java.lang.Object get(long, java.util.concurrent.TimeUnit);
    boolean isCancelled();
    boolean isDone();
}

-keep,allowoptimization class com.wangzan101.mika.cap.phone.PhoneServices {
    com.wangzan101.mika.cap.phone.PhoneServices$Companion Companion;
    com.wangzan101.mika.core.access.AppAccessPolicy getEventAccess();
    com.wangzan101.mika.cap.phone.shell.HelperHub getHub();
    com.wangzan101.mika.settings.RecoverySettings getRecoverySettings();
    void setEventAccess(com.wangzan101.mika.core.access.AppAccessPolicy);
}

-keep,allowoptimization class com.wangzan101.mika.cap.phone.PhoneServices$Companion {
    com.wangzan101.mika.cap.phone.PhoneServices of(android.content.Context);
}

-keep,allowoptimization class com.wangzan101.mika.cap.phone.a11y.PhoneOcr {
    com.wangzan101.mika.cap.phone.a11y.PhoneOcr INSTANCE;
    java.lang.Object read(android.graphics.Bitmap, kotlin.coroutines.Continuation);
}

-keep,allowoptimization class com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility {
    com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility$Companion Companion;
}

-keep,allowoptimization class com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility$Companion {
    kotlinx.coroutines.flow.StateFlow getInstance();
}

-keep,allowoptimization class com.wangzan101.mika.cap.phone.shell.HelperHub {
    kotlinx.coroutines.flow.StateFlow getShell();
}

-keep,allowoptimization class com.wangzan101.mika.core.access.AppAccessState {
    <init>(java.util.Set, java.util.Set, java.util.Map, boolean, long, int, kotlin.jvm.internal.DefaultConstructorMarker);
}

-keep,allowoptimization class com.wangzan101.mika.core.uistate.ScreenPort {
    java.lang.Object snapshot(kotlin.coroutines.Continuation);
    java.lang.Object tapRef(java.lang.String, java.lang.String, kotlin.coroutines.Continuation);
}

-keep,allowoptimization class com.wangzan101.mika.core.uistate.ScreenPort$DefaultImpls {
    java.lang.Object openApp$default(com.wangzan101.mika.core.uistate.ScreenPort, java.lang.String, boolean, kotlin.coroutines.Continuation, int, java.lang.Object);
}

-keep,allowoptimization class com.wangzan101.mika.core.uistate.ScreenSnapshot {
    boolean getChangedDuringRead();
    java.util.List getElements();
    boolean getHasWindow();
    java.lang.String getPackageName();
    boolean getProtected();
    java.lang.String getSnapshotId();
}

-keep,allowoptimization class com.wangzan101.mika.core.uistate.UiElement {
    boolean getClickable();
    java.lang.String getName();
    java.lang.String getRef();
}

-keep,allowoptimization class com.wangzan101.mika.core.uistate.VisibleTextLine {
    java.lang.String getText();
}

-keep,allowoptimization class com.wangzan101.mika.settings.RecoverySettings {
    kotlinx.coroutines.flow.StateFlow getConsent();
}

-keep,allowoptimization class com.wangzan101.mika.shell.IMikaShell {
    int[] identity();
    java.lang.String packageOfTask(int);
    int topTaskId(int);
}

-keep,allowoptimization class kotlin.ExceptionsKt {
    java.lang.String stackTraceToString(java.lang.Throwable);
}

-keep,allowoptimization class kotlin.Lazy {
    java.lang.Object getValue();
}

-keep,allowoptimization class kotlin.LazyKt {
    kotlin.Lazy lazy(kotlin.jvm.functions.Function0);
}

-keep,allowoptimization class kotlin.Pair {
    java.lang.Object component1();
    java.lang.Object component2();
}

-keep,allowoptimization class kotlin.Result {
    kotlin.Result$Companion Companion;
    java.lang.Object constructor-impl(java.lang.Object);
    java.lang.Throwable exceptionOrNull-impl(java.lang.Object);
}

-keep,allowoptimization class kotlin.ResultKt {
    java.lang.Object createFailure(java.lang.Throwable);
    void throwOnFailure(java.lang.Object);
}

-keep,allowoptimization class kotlin.TuplesKt {
    kotlin.Pair to(java.lang.Object, java.lang.Object);
}

-keep,allowoptimization class kotlin.Unit {
    kotlin.Unit INSTANCE;
}

-keep,allowoptimization class kotlin.collections.ArraysKt {
    boolean contains(java.lang.Object[], java.lang.Object);
    void fill$default(byte[], byte, int, int, int, java.lang.Object);
    java.util.List toList(int[]);
}

-keep,allowoptimization class kotlin.collections.CollectionsKt {
    int collectionSizeOrDefault(java.lang.Iterable, int);
    java.lang.String joinToString$default(java.lang.Iterable, java.lang.CharSequence, java.lang.CharSequence, java.lang.CharSequence, int, java.lang.CharSequence, kotlin.jvm.functions.Function1, int, java.lang.Object);
    java.util.List listOf(java.lang.Object[]);
    java.util.List plus(java.util.Collection, java.lang.Iterable);
    java.util.Set toSet(java.lang.Iterable);
}

-keep,allowoptimization class kotlin.collections.MapsKt {
    int mapCapacity(int);
}

-keep,allowoptimization class kotlin.coroutines.Continuation {
    void resumeWith(java.lang.Object);
}

-keep,allowoptimization class kotlin.coroutines.ContinuationKt {
    kotlin.coroutines.Continuation createCoroutine(kotlin.jvm.functions.Function1, kotlin.coroutines.Continuation);
}

-keep,allowoptimization class kotlin.coroutines.EmptyCoroutineContext {
    kotlin.coroutines.EmptyCoroutineContext INSTANCE;
}

-keep,allowoptimization class kotlin.coroutines.intrinsics.IntrinsicsKt {
    java.lang.Object getCOROUTINE_SUSPENDED();
    kotlin.coroutines.Continuation intercepted(kotlin.coroutines.Continuation);
}

-keep,allowoptimization class kotlin.coroutines.jvm.internal.Boxing {
    java.lang.Boolean boxBoolean(boolean);
    java.lang.Integer boxInt(int);
}

-keep,allowoptimization class kotlin.coroutines.jvm.internal.ContinuationImpl {
    <init>(kotlin.coroutines.Continuation);
}

-keep,allowoptimization class kotlin.coroutines.jvm.internal.DebugProbesKt {
    void probeCoroutineSuspended(kotlin.coroutines.Continuation);
}

-keep,allowoptimization class kotlin.coroutines.jvm.internal.SuspendLambda {
    <init>(int, kotlin.coroutines.Continuation);
}

-keep,allowoptimization class kotlin.io.CloseableKt {
    void closeFinally(java.io.Closeable, java.lang.Throwable);
}

-keep,allowoptimization class kotlin.io.FilesKt {
    boolean deleteRecursively(java.io.File);
    byte[] readBytes(java.io.File);
    void writeText$default(java.io.File, java.lang.String, java.nio.charset.Charset, int, java.lang.Object);
}

-keep,allowoptimization class kotlin.io.TextStreamsKt {
    java.lang.String readText(java.io.Reader);
}

-keep,allowoptimization class kotlin.jvm.functions.Function1 {
    java.lang.Object invoke(java.lang.Object);
}

-keep,allowoptimization class kotlin.jvm.internal.FunctionReferenceImpl {
    <init>(int, java.lang.Object, java.lang.Class, java.lang.String, java.lang.String, int);
}

-keep,allowoptimization class kotlin.jvm.internal.Intrinsics {
    boolean areEqual(java.lang.Object, java.lang.Object);
    void checkNotNull(java.lang.Object);
    void checkNotNull(java.lang.Object, java.lang.String);
    void checkNotNullExpressionValue(java.lang.Object, java.lang.String);
    void checkNotNullParameter(java.lang.Object, java.lang.String);
}

-keep,allowoptimization class kotlin.jvm.internal.Lambda {
    <init>(int);
}

-keep,allowoptimization class kotlin.jvm.internal.Ref$BooleanRef {
    <init>();
    boolean element;
}

-keep,allowoptimization class kotlin.jvm.internal.Ref$ObjectRef {
    <init>();
    java.lang.Object element;
}

-keep,allowoptimization class kotlin.jvm.internal.StringCompanionObject {
    kotlin.jvm.internal.StringCompanionObject INSTANCE;
}

-keep,allowoptimization class kotlin.ranges.RangesKt {
    int coerceAtLeast(int, int);
}

-keep,allowoptimization class kotlin.text.Charsets {
    java.nio.charset.Charset US_ASCII;
    java.nio.charset.Charset UTF_8;
}

-keep,allowoptimization class kotlin.text.Regex {
    <init>(java.lang.String);
    boolean matches(java.lang.CharSequence);
    java.lang.String replace(java.lang.CharSequence, java.lang.String);
}

-keep,allowoptimization class kotlin.text.StringsKt {
    boolean contains(java.lang.CharSequence, java.lang.CharSequence, boolean);
    boolean contains$default(java.lang.CharSequence, java.lang.CharSequence, boolean, int, java.lang.Object);
    boolean isBlank(java.lang.CharSequence);
    java.util.List split$default(java.lang.CharSequence, char[], boolean, int, int, java.lang.Object);
    boolean startsWith$default(java.lang.String, java.lang.String, boolean, int, java.lang.Object);
    java.lang.String take(java.lang.String, int);
    java.lang.CharSequence trim(java.lang.CharSequence);
}

-keep,allowoptimization class kotlin.time.Duration {
    kotlin.time.Duration$Companion Companion;
}

-keep,allowoptimization class kotlin.time.DurationKt {
    long toDuration(int, kotlin.time.DurationUnit);
}

-keep,allowoptimization class kotlin.time.DurationUnit {
    kotlin.time.DurationUnit SECONDS;
}

-keep,allowoptimization class kotlinx.coroutines.BuildersKt {
    kotlinx.coroutines.Deferred async(kotlinx.coroutines.CoroutineScope, kotlin.coroutines.CoroutineContext, kotlinx.coroutines.CoroutineStart, kotlin.jvm.functions.Function2);
    java.lang.Object runBlocking(kotlin.coroutines.CoroutineContext, kotlin.jvm.functions.Function2);
    java.lang.Object runBlocking$default(kotlin.coroutines.CoroutineContext, kotlin.jvm.functions.Function2, int, java.lang.Object);
    java.lang.Object withContext(kotlin.coroutines.CoroutineContext, kotlin.jvm.functions.Function2, kotlin.coroutines.Continuation);
}

-keep,allowoptimization class kotlinx.coroutines.CancellableContinuation {
    void resume(java.lang.Object, kotlin.jvm.functions.Function1);
}

-keep,allowoptimization class kotlinx.coroutines.CancellableContinuationImpl {
    <init>(kotlin.coroutines.Continuation, int);
    java.lang.Object getResult();
    void initCancellability();
}

-keep,allowoptimization class kotlinx.coroutines.CoroutineStart {
    kotlinx.coroutines.CoroutineStart DEFAULT;
    kotlinx.coroutines.CoroutineStart UNDISPATCHED;
}

-keep,allowoptimization class kotlinx.coroutines.Deferred {
    java.lang.Object await(kotlin.coroutines.Continuation);
}

-keep,allowoptimization class kotlinx.coroutines.DelayKt {
    java.lang.Object delay(long, kotlin.coroutines.Continuation);
}

-keep,allowoptimization class kotlinx.coroutines.Dispatchers {
    kotlinx.coroutines.CoroutineDispatcher getIO();
    kotlinx.coroutines.MainCoroutineDispatcher getMain();
    kotlinx.coroutines.CoroutineDispatcher getUnconfined();
}

-keep,allowoptimization class kotlinx.coroutines.ExecutorsKt {
    kotlinx.coroutines.CoroutineDispatcher from(java.util.concurrent.Executor);
}

-keep,allowoptimization class kotlinx.coroutines.Job$DefaultImpls {
    void cancel$default(kotlinx.coroutines.Job, java.util.concurrent.CancellationException, int, java.lang.Object);
}

-keep,allowoptimization class kotlinx.coroutines.NonCancellable {
    kotlinx.coroutines.NonCancellable INSTANCE;
}

-keep,allowoptimization class kotlinx.coroutines.TimeoutKt {
    java.lang.Object withTimeout(long, kotlin.jvm.functions.Function2, kotlin.coroutines.Continuation);
    java.lang.Object withTimeout-KLykuaI(long, kotlin.jvm.functions.Function2, kotlin.coroutines.Continuation);
    java.lang.Object withTimeoutOrNull(long, kotlin.jvm.functions.Function2, kotlin.coroutines.Continuation);
}

-keep,allowoptimization class kotlinx.coroutines.flow.FlowKt {
    java.lang.Object first(kotlinx.coroutines.flow.Flow, kotlin.jvm.functions.Function2, kotlin.coroutines.Continuation);
}

-keep,allowoptimization class kotlinx.coroutines.flow.StateFlow {
    java.lang.Object getValue();
}

-keep,allowoptimization class kotlinx.coroutines.sync.Mutex {
    java.lang.Object lock(java.lang.Object, kotlin.coroutines.Continuation);
    void unlock(java.lang.Object);
}

-keep,allowoptimization class kotlinx.coroutines.sync.MutexKt {
    kotlinx.coroutines.sync.Mutex Mutex$default(boolean, int, java.lang.Object);
}

-keep,allowoptimization class org.conscrypt.Conscrypt {
    java.security.Provider newProvider();
}

-keep,allowoptimization class org.vosk.Model {
    <init>(java.lang.String);
    void close();
}

-keep,allowoptimization class org.vosk.Recognizer {
    <init>(org.vosk.Model, float);
    boolean acceptWaveForm(short[], int);
    void close();
    java.lang.String getPartialResult();
    java.lang.String getResult();
}
