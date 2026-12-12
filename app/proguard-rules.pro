-keepattributes JavascriptInterface,AnnotationDefault,Signature,InnerClasses
-keep class com.conversionvault.app.bridge.AndroidBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.conversionvault.app.data.** { *; }
-keep class com.conversionvault.app.engine.** { *; }
-keep class com.arthenica.ffmpegkit.** { *; }
