# MotoHertz v1.0.0 ProGuard / R8 Rules
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# Keep Android service / tile entry points
-keep class com.motohertz.intercom.service.IntercomService { *; }
-keep class com.motohertz.intercom.service.IntercomTileService { *; }

# Keep enum values() / valueOf() for serialized domain & preference enums
-keepclassmembers enum com.motohertz.intercom.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# ZXing Embedded QR scanner & encoder
-keep class com.journeyapps.barcodescanner.** { *; }
-keep class com.google.zxing.** { *; }
-dontwarn com.google.zxing.**
-dontwarn com.journeyapps.barcodescanner.**

# Coroutines R8 optimization hints
-dontwarn kotlinx.coroutines.debug.**
-dontwarn java.lang.invoke.MethodHandle

# Strip verbose/debug logs in release builds to minimize overhead
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
