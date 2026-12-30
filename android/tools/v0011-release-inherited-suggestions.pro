# Exact bytecode entrypoints used by the separate optimized-release smoke APK.
# Application R8 cannot see calls from instrumentation and can inline/remove
# these otherwise live methods. Keep their ABI, while optimizing method bodies.
# This is intentionally active for both ARM64 shipping and x86_64 QA builds,
# so their optimized production code has the same rules. No package-wide keep.
# Recheck these members when changing the smoke tests or test runner versions.

-keep,allowoptimization class androidx.concurrent.futures.AbstractResolvableFuture {
    void addListener(java.lang.Runnable, java.util.concurrent.Executor);
    boolean cancel(boolean);
    java.lang.Object get();
    java.lang.Object get(long, java.util.concurrent.TimeUnit);
    boolean isCancelled();
    boolean isDone();
}

-keep,allowoptimization class kotlin.ExceptionsKt__ExceptionsKt {
    java.lang.String stackTraceToString(java.lang.Throwable);
}

-keep,allowoptimization class kotlin.LazyKt__LazyJVMKt {
    kotlin.Lazy lazy(kotlin.jvm.functions.Function0);
}

-keep,allowoptimization class kotlin.collections.ArraysKt___ArraysJvmKt {
    void fill$default(byte[], byte, int, int, int, java.lang.Object);
}

-keep,allowoptimization class kotlin.collections.ArraysKt___ArraysKt {
    boolean contains(java.lang.Object[], java.lang.Object);
    java.util.List toList(int[]);
}

-keep,allowoptimization class kotlin.collections.CollectionsKt__CollectionsKt {
    java.util.List listOf(java.lang.Object[]);
}

-keep,allowoptimization class kotlin.collections.CollectionsKt__IterablesKt {
    int collectionSizeOrDefault(java.lang.Iterable, int);
}

-keep,allowoptimization class kotlin.collections.CollectionsKt___CollectionsKt {
    java.lang.String joinToString$default(java.lang.Iterable, java.lang.CharSequence, java.lang.CharSequence, java.lang.CharSequence, int, java.lang.CharSequence, kotlin.jvm.functions.Function1, int, java.lang.Object);
    java.util.List plus(java.util.Collection, java.lang.Iterable);
    java.util.Set toSet(java.lang.Iterable);
}

-keep,allowoptimization class kotlin.collections.MapsKt__MapsJVMKt {
    int mapCapacity(int);
}

-keep,allowoptimization class kotlin.coroutines.intrinsics.IntrinsicsKt__IntrinsicsJvmKt {
    kotlin.coroutines.Continuation intercepted(kotlin.coroutines.Continuation);
}

-keep,allowoptimization class kotlin.coroutines.intrinsics.IntrinsicsKt__IntrinsicsKt {
    java.lang.Object getCOROUTINE_SUSPENDED();
}

-keep,allowoptimization class kotlin.io.FilesKt__FileReadWriteKt {
    byte[] readBytes(java.io.File);
    void writeText$default(java.io.File, java.lang.String, java.nio.charset.Charset, int, java.lang.Object);
}

-keep,allowoptimization class kotlin.io.FilesKt__UtilsKt {
    boolean deleteRecursively(java.io.File);
}

-keep,allowoptimization class kotlin.ranges.RangesKt___RangesKt {
    int coerceAtLeast(int, int);
}

-keep,allowoptimization class kotlin.text.StringsKt__StringsJVMKt {
    boolean startsWith$default(java.lang.String, java.lang.String, boolean, int, java.lang.Object);
}

-keep,allowoptimization class kotlin.text.StringsKt__StringsKt {
    boolean contains(java.lang.CharSequence, java.lang.CharSequence, boolean);
    boolean contains$default(java.lang.CharSequence, java.lang.CharSequence, boolean, int, java.lang.Object);
    boolean isBlank(java.lang.CharSequence);
    java.util.List split$default(java.lang.CharSequence, char[], boolean, int, int, java.lang.Object);
    java.lang.CharSequence trim(java.lang.CharSequence);
}

-keep,allowoptimization class kotlin.text.StringsKt___StringsKt {
    java.lang.String take(java.lang.String, int);
}

