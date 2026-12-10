# Preserve @JavascriptInterface methods and annotation metadata under R8 minification
-keepattributes JavascriptInterface,AnnotationDefault,RuntimeVisibleAnnotations
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.litebox.core.webview.bridge.** { *; }
-keepclassmembers class com.litebox.core.webview.bridge.** { *; }
