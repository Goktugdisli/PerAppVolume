-keep class com.cepheus.perappvolume.xposed.XposedEntry { *; }
-keep class com.cepheus.perappvolume.xposed.** { *; }
-keep class com.cepheus.perappvolume.shared.** { *; }

-keepattributes SourceFile,LineNumberTable

-dontwarn de.robv.android.xposed.**
-keep class de.robv.android.xposed.** { *; }
