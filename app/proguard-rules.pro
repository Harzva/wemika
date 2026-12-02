# Keep HelperMain (launched directly via app_process, not referenced in AndroidManifest.xml)
-keep class com.wangzan101.mika.shell.HelperMain {
    public static void main(java.lang.String[]);
}

# Keep shell AIDL / hidden-API reflection entry points and stubs
-keep class com.wangzan101.mika.cap.phone.shell.** { *; }

# Keep WebView @JavascriptInterface methods (TerminalWebView.Bridge)
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep Protobuf lite generated classes
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite { *; }

# Keep kotlinx.serialization serializers and fields
-keepclassmembers class * {
    @kotlinx.serialization.Serializable <fields>;
}
-keep,includedescriptorclasses class com.wangzan101.mika.**$$serializer { *; }
-keepclassmembers class kotlinx.serialization.json.** { *; }

# Keep Route enum names for NavStack.Saver
-keep enum com.wangzan101.mika.ui.Route { *; }

# Suppress warnings for optional runtime providers/APIs
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn java.lang.invoke.**
-dontwarn sun.misc.Unsafe
