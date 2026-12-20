# Keep Android Car App Library templates, callbacks, and services
-keep class androidx.car.app.** { *; }
-keep class com.autocast.player.car.** { *; }
-keep class com.autocast.player.service.** { *; }

# Keep transparent share / clipboard receiver activities
-keep class com.autocast.player.ui.ShareReceiverActivity { *; }
-keep class com.autocast.player.ui.QueueShareReceiverActivity { *; }
-keep class com.autocast.player.ui.ClipboardCastActivity { *; }

# Keep custom View constructors used from XML layouts
-keepclassmembers class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# NewPipeExtractor / Mozilla Rhino
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.tools.**
-dontwarn org.schabi.newpipe.extractor.**
-dontwarn java.beans.**
-dontwarn javax.script.**
-dontwarn jdk.dynalink.**
