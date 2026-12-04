# Keep application classes and models, including the reflectively created ViewModel.
-keep class com.sakura.livephoto.** { *; }

# Preserve metadata needed by Android components and Kotlin reflection.
-keepattributes *Annotation*, InnerClasses, EnclosingMethod, Signature, SourceFile, LineNumberTable

# Coroutines service lookup.
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}

# Compose 1.10 creates this ViewModel reflectively with NewInstanceFactory.
-keep class androidx.compose.ui.platform.LifecycleRetainedValuesStoreOwner {
    <init>();
}

# Keep enums used by app state through generated helpers.
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
