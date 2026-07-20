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

# Kotlin serializers and Room/Firebase instantiate these models reflectively.
-keep class com.lagradost.cloudstream3.hs.history.** { *; }
-keep class **$$serializer { *; }
-keepclassmembers class **$Companion { kotlinx.serialization.KSerializer serializer(...); }

# Rhino exposes optional desktop-Java adapters that are never used on Android.
-dontwarn java.beans.BeanDescriptor
-dontwarn java.beans.BeanInfo
-dontwarn java.beans.IntrospectionException
-dontwarn java.beans.Introspector
-dontwarn java.beans.PropertyDescriptor
-dontwarn javax.script.ScriptEngineFactory
