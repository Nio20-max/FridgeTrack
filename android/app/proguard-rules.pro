# FridgeTrack ProGuard rules
-keep class de.fridgetrack.app.model.** { *; }

# tess-two (com.rmtheis:tess-two) / Leptonica native JNI bindings
-keep class com.googlecode.tesseract.android.** { *; }
-keep class com.googlecode.leptonica.android.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
