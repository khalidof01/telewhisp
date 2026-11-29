# Telewhisp: R8 may trim and compact the libraries, but the app's own classes stay exactly as written
# (the page talks to them by name through the WebView bridge, and the manifest names them).
-keep class com.hamsa.chat.** { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
