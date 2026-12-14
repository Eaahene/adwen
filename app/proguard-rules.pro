# JNI: keep native methods and the token callback called from C++
-keep class app.adwen.engine.LlamaNative { *; }
-keep interface app.adwen.engine.LlamaNative$TokenCallback { *; }
-keep class * implements app.adwen.engine.LlamaNative$TokenCallback { boolean onToken(java.lang.String); }

# pdfbox-android: fonts and resources are found by name at runtime; JPEG2000 support is optional
-keep class com.tom_roush.pdfbox.** { *; }
-keep class com.tom_roush.fontbox.** { *; }
-keep class com.tom_roush.harmony.** { *; }
-dontwarn com.gemalto.jp2.**
-dontwarn org.bouncycastle.**
-dontwarn javax.xml.bind.**
