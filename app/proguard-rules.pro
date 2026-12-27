# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.kts.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# .cs3 files are compiled against CloudStream's public JVM ABI and loaded through
# PathClassLoader at runtime. R8 cannot see those calls, so public/protected names
# and members must remain stable even in the Q10 shrunk build.
-keepattributes RuntimeVisibleAnnotations,RuntimeInvisibleAnnotations,AnnotationDefault,Signature,InnerClasses,EnclosingMethod
-keep public class com.lagradost.cloudstream3.** { public protected *; }
-keep public interface com.lagradost.cloudstream3.** { public protected *; }
-keep public enum com.lagradost.cloudstream3.** { public protected *; }

# External .cs3 plugins are Kotlin/JVM bytecode and link directly against
# Kotlin file facades (SetsKt, CollectionsKt, StringsKt, BuildersKt, ...).
# These calls are invisible to R8 because plugins are downloaded after install,
# so keep the public runtime ABI stable in release builds.
-keep public class kotlin.** { public protected *; }
-keep public interface kotlin.** { public protected *; }
-keep public enum kotlin.** { public protected *; }
-keep public class kotlinx.coroutines.** { public protected *; }
-keep public interface kotlinx.coroutines.** { public protected *; }
-keep public enum kotlinx.coroutines.** { public protected *; }
-keep public class kotlinx.serialization.** { public protected *; }
-keep public interface kotlinx.serialization.** { public protected *; }
-keep public enum kotlinx.serialization.** { public protected *; }

# The repository plugins also compile against these host-provided networking and
# parsing APIs. Keep their public JVM surface because R8 cannot inspect calls
# originating in APK-external plugin dex files.
-keep public class com.lagradost.nicehttp.** { public protected *; }
-keep public interface com.lagradost.nicehttp.** { public protected *; }
-keep public class com.fasterxml.jackson.core.type.TypeReference { public protected *; }
-keep public class com.fasterxml.jackson.databind.ObjectMapper { public protected *; }
-keep public class com.fasterxml.jackson.databind.json.JsonMapper { public protected *; }
-keep public class okhttp3.** { public protected *; }
-keep public interface okhttp3.** { public protected *; }
-keep public class okio.** { public protected *; }
-keep public interface okio.** { public protected *; }
-keep public class org.jsoup.** { public protected *; }
-keep public interface org.jsoup.** { public protected *; }

# Kotlin serializers and Room/Firebase instantiate these models reflectively.
-keep class com.lagradost.cloudstream3.hs.history.** { *; }
-keep class **$$serializer { *; }
-keepclassmembers class **$Companion { kotlinx.serialization.KSerializer serializer(...); }

# Keep WebView JavascriptInterface bridges from R8 shrinking/obfuscation.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.lagradost.cloudstream3.ui.player.HsEmbedPlayerController$HsAiWebBridge { *; }

# Rhino exposes optional desktop-Java adapters that are never used on Android.
-dontwarn java.beans.BeanDescriptor
-dontwarn java.beans.BeanInfo
-dontwarn java.beans.IntrospectionException
-dontwarn java.beans.Introspector
-dontwarn java.beans.PropertyDescriptor
-dontwarn javax.script.ScriptEngineFactory
