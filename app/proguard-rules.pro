# Keep Retrofit & Gson model classes from obfuscation if minifyEnabled is turned on
-keep class com.bracu.cse489.smartlandmarks.model.** { *; }
-keepattributes Signature
-keepattributes *Annotation*
