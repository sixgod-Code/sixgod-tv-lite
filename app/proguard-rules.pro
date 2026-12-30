# Keep Media3 reflection classes safe when R8 minification is enabled
-dontwarn androidx.media3.**
-keep class androidx.media3.** { *; }
