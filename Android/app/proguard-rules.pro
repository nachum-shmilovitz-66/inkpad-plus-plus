# Called from C++ by name (app/src/main/cpp): the drawing bridge and the editor view's callbacks.
-keep class app.inkpad.engine.NativeCanvas { *; }
-keep class app.inkpad.engine.Engine { *; }
-keep class app.inkpad.engine.ScintillaView { *** fromEngine*(...); }
-keepclasseswithmembernames class * { native <methods>; }
