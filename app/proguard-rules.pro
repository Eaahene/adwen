# JNI: keep native methods and the token callback called from C++
-keep class app.adwen.engine.LlamaNative { *; }
-keep interface app.adwen.engine.LlamaNative$TokenCallback { *; }
-keep class * implements app.adwen.engine.LlamaNative$TokenCallback { boolean onToken(java.lang.String); }
