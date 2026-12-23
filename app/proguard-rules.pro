# Keep line numbers for readable crash stack traces.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Keep XML pull parser API intact (provided by the Android framework).
-keep interface org.xmlpull.v1.** { *; }
-dontwarn org.xmlpull.v1.**

# Keep Kotlin annotations used by Compose/AndroidX runtime metadata.
-keepattributes *Annotation*,InnerClasses,EnclosingMethod,Signature
