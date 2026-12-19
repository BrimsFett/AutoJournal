# Keep JavascriptInterface methods
-keepclassmembers class com.autojournal.app.MainActivity$AndroidBridge {
    @android.webkit.JavascriptInterface <methods>;
}
