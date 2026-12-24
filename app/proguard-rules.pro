# ==============================================================================
# Gaku-redone R8 / ProGuard Rules
# Preserves all JNI bridges, LiteRT 2.5.0, MindSpore/Kirin NPU, Gson/Retrofit
# DTOs, WorkManager workers, Preferences fragments, and Android XML components.
# ==============================================================================

# Preserve generic signatures, inner class tables, and runtime annotations (Gson, Retrofit, Kotlin)
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*,SourceFile,LineNumberTable

# ------------------------------------------------------------------------------
# 1. JNI Native Bridges (CRITICAL — exact class & method names bound by C++/Rust)
# ------------------------------------------------------------------------------
-keep class io.gaku.nativebridge.GakuNative { *; }
-keep class app.gaku.dictionary.sudachi.SudachiNative { *; }

-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keepclassmembers class * {
    native <methods>;
}

# ------------------------------------------------------------------------------
# 2. AI / OCR Runtimes: LiteRT 2.5.0 (GMS-free) & MindSpore Lite (Huawei Kirin)
# ------------------------------------------------------------------------------
-keep class com.google.ai.edge.litert.** { *; }
-keep class org.tensorflow.lite.** { *; }
-keep class com.mindspore.** { *; }

-dontwarn com.google.ai.edge.litert.**
-dontwarn org.tensorflow.lite.**
-dontwarn com.mindspore.**

# ------------------------------------------------------------------------------
# 3. App Data Models, Gson / Retrofit DTOs, & Imported Dictionary Catalog
# ------------------------------------------------------------------------------
-keep class app.gaku.model.** { *; }
-keep class app.gaku.srs.** { *; }
-keep class io.gaku.tts.** { *; }
-keep class io.gaku.ai.** { *; }
-keep class app.gaku.dictionary.imported.** { *; }

# Gson runtime reflection & @SerializedName fields
-keep class com.google.gson.** { *; }
-keep class * extends com.google.gson.TypeAdapter
-keep class * extends com.google.gson.TypeAdapterFactory
-keep class * extends com.google.gson.JsonSerializer
-keep class * extends com.google.gson.JsonDeserializer
-keep class * extends com.google.gson.reflect.TypeToken
-keepclassmembers,allowobfuscation class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

# Retrofit 2 & OkHttp 4
-keepattributes Exceptions,RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations
-keepclassmembers,allowshrinking,allowobfuscation interface * {
    @retrofit2.http.* <methods>;
}
-if interface * { @retrofit2.http.* <methods>; }
-keep,allowobfuscation interface <1>
-if interface * { @retrofit2.http.* <methods>; }
-keep,allowobfuscation class ** extends <1>
-dontwarn retrofit2.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# ------------------------------------------------------------------------------
# 4. Android Components, Preferences, Fragments, Views, & WorkManager
# ------------------------------------------------------------------------------
-keep class * extends androidx.preference.PreferenceFragmentCompat { *; }
-keep class app.gaku.ui.SettingsActivity$Fragment { *; }
-keep public class * extends androidx.preference.Preference {
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
    public <init>(android.content.Context, android.util.AttributeSet, int, int);
}

-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class app.gaku.SyncWorker { *; }

-keep public class * extends android.app.Activity
-keep public class * extends android.app.Application
-keep public class * extends android.app.Service
-keep public class * extends android.content.BroadcastReceiver
-keep public class * extends android.content.ContentProvider
-keep public class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# Enums (valueOf / values used in preferences & JSON parsing)
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Kotlin Coroutines internal atomic field updaters & service loaders
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}
