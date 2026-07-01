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

# ========================================
# JNI / Native 相关规则
# ========================================

# 保护所有 JNI 相关的类和方法
-keepclasseswithmembernames class * {
    native <methods>;
}

# 保护 NativeFileScanner 类（JNI 接口）
-keep class com.tencent.weishi.file.NativeFileScanner {
    *;
}

# 保护 NativeFileEntry 类（C++ 会创建这个类的实例）
-keep class com.tencent.weishi.file.NativeFileEntry {
    *;
}

# 保护所有 native 方法
-keepclassmembers class * {
    native <methods>;
}
