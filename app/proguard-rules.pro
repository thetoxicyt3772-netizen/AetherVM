# Keep JNI entry points invoked from native code
-keepclasseswithmembernames class * {
    native <methods>;
}

-keep class com.aethervm.app.core.engine.NativeBridge { *; }
-keep class com.aethervm.app.core.model.** { *; }
