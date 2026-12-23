# Core's functions are found by name: JNA fills in the interfaces and structures at run time.
-keep class uniffi.beebeeb_uniffi.** { *; }
-keep class com.sun.jna.** { *; }
-keep class * extends com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keepattributes Signature, InnerClasses, EnclosingMethod, *Annotation*
# JNA mentions the desktop's windows; Android has none.
-dontwarn java.awt.**

# Readable crash reports without the names of files.
-keepattributes SourceFile, LineNumberTable
-renamesourcefileattribute SourceFile
