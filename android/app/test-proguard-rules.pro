# Error Prone's compile-time annotation in the instrumentation dependencies
# mentions Java compiler metadata. Android has no javax.lang.model implementation;
# this annotation is never executed. Keep this exception out of the app APK rules.
-dontwarn javax.lang.model.element.Modifier
# AndroidX runner's compile-time Error Prone annotations are not runtime code.
-dontwarn com.google.errorprone.annotations.CanIgnoreReturnValue
-dontwarn com.google.errorprone.annotations.MustBeClosed
