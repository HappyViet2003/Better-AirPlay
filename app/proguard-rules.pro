# JNI: Namen müssen zu den C-Funktionen passen.
-keepclasseswithmembernames class * { native <methods>; }
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**

# Lesbare Absturzberichte
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
