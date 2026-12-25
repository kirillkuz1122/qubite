# Понятные трассировки ошибок.
-keepattributes SourceFile,LineNumberTable

# Мост сайта с приложением: методы зовёт JavaScript.
-keepclassmembers class * { @android.webkit.JavascriptInterface <methods>; }

# Нативные библиотеки зовут эти классы по имени.
-keep class androidx.ink.** { *; }

# ML Kit создаёт свои части через рефлексию.
-keep class com.google.mlkit.** { *; }
-keep class * implements com.google.firebase.components.ComponentRegistrar { <init>(); }
-dontwarn com.google.mlkit.**
