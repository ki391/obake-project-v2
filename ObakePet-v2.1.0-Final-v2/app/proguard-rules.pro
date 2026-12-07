# Keep AndroidManifest components
-keep public class * extends android.app.Activity
-keep public class * extends android.app.Service
-keep public class * extends android.content.BroadcastReceiver
-keep public class * extends android.service.quicksettings.TileService

# Keep OpenGL ES / GLSurfaceView custom classes
-keep class com.obakepet.companion.Obake3DView { *; }
-keep class com.obakepet.companion.Obake3DView$* { *; }

# Keep Kotlin Coroutines & Flow state classes
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-dontwarn kotlinx.coroutines.**

# Strip debug logs in release builds
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
