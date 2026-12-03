# Applied automatically to every app that depends on com.purpleume:rtc.

# libwebrtc calls into Java from native code by name (JNI): its classes and members must
# keep their names and must not be removed.
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

# The JNI glue of libwebrtc looks up org.jni_zero.JniInit by name in JNI_OnLoad and aborts the
# process when it is missing (SIGILL while the native library loads).
-keep class org.jni_zero.** { *; }
-dontwarn org.jni_zero.**

# Services are instantiated by the system from the manifest entry (the SDK's own for screen
# sharing, the application's for RoomForegroundService).
-keep class com.purpleume.rtc.ScreenCaptureService
-keep class com.purpleume.rtc.RoomForegroundService

# Inflated from layout XML by class name.
-keep class com.purpleume.rtc.TextureViewRenderer { <init>(android.content.Context, android.util.AttributeSet); }

# OkHttp ships its own rules; these silence optional TLS providers it probes for.
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
