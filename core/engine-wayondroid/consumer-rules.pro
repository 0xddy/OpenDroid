# Preserve JNI binding class and native method signatures required by libvine_runtime.so
-keep class com.hexadecinull.vineos.native.VineRuntime {
    native <methods>;
}
