# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# ---- Release R8 rules (enabled by default; opt out with -Pv2rayng.release.r8=false) ----
# LSPosed discovers these entry points from assets/xposed_init and META-INF/xposed.
-keep class com.v2ray.ang.xposed.XposedInit { *; }
-keep class com.v2ray.ang.xposed.XposedInitModern101 { *; }
-keep class com.v2ray.ang.xposed.ipc.** { *; }
-keep class com.v2ray.ang.xposed.hooks.** { *; }

# gomobile JNI bindings and Seq dispatch tables are looked up by runtime names.
-keep class go.** { *; }
-keep class libv2ray.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# MMKV is initialized through its native library and keeps a small JNI bridge.
-keep class com.tencent.mmkv.** { *; }

# JSON is stored in MMKV and exchanged with the Go core. Gson accesses fields reflectively.
-keepattributes Signature,*Annotation*,InnerClasses,EnclosingMethod
-keep class com.v2ray.ang.dto.** { *; }
-keepclassmembers,allowobfuscation class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

# Kotlin metadata is only needed by reflection-based libraries during debugging.
-dontwarn org.jetbrains.annotations.**
