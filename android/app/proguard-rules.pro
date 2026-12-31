# Keep line numbers & source names for readable crash traces in release builds
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# PhotonShare protocol, Room database entities/DAOs, Turbo engine, Radar custom view, and RaptorQ bridge
-keep class app.photonshare.protocol.** { *; }
-keep class app.photonshare.data.** { *; }
-keep class app.photonshare.turbo.** { *; }
-keep class app.photonshare.ui.RadarView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keep class app.photonshare.engine.RaptorQCodec { *; }
-keep class app.photonshare.engine.RaptorQCodec$** { *; }
-keep class * extends androidx.room.RoomDatabase { *; }
-keepclassmembers class * {
    @androidx.room.* <methods>;
}

# Native / JNI bindings: ZXing-C++, Zstandard, WebRTC, RaptorQ Kotlin
-keep class zxingcpp.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
-keep class com.github.luben.zstd.** { *; }
-keep class org.webrtc.** { *; }
-keep class io.github.andreypfau.raptorq.** { *; }

# CameraX reflection providers
-keep class androidx.camera.camera2.Camera2Config$DefaultProvider { *; }

# Suppress benign optional desktop/reflection warnings from Bouncy Castle & ZXing
-dontwarn org.bouncycastle.**
-dontwarn com.google.zxing.**
-dontwarn java.awt.**
-dontwarn javax.naming.**
-dontwarn org.slf4j.**
