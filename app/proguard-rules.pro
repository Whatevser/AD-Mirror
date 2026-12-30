# Keep Shizuku API, Provider, and our UserService + AIDL interfaces intact under R8
-keep class rikka.shizuku.** { *; }
-keep interface rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep interface moe.shizuku.** { *; }
-keep class com.admirror.app.IMirrorUserService { *; }
-keep class com.admirror.app.IMirrorUserService$* { *; }
-keep class com.admirror.app.shizuku.MirrorUserService { *; }

# Keep hidden Android framework reflection targets if referenced
-dontwarn android.media.audiopolicy.**
-dontwarn android.view.SurfaceControl
-dontwarn android.hardware.display.**
-dontwarn android.app.ActivityThread
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**
