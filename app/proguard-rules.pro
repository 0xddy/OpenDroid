# OpenDroid host application ProGuard / R8 rules
# JNI rules for libvine_runtime.so are contributed via :engine:wayondroid consumer-rules.pro

# Conscrypt ships keep rules for its JNI and reflection entry points.
# The pre-Lollipop socket adapters reference platform types absent on API 29+.
-dontwarn com.android.org.conscrypt.SSLParametersImpl
-dontwarn org.apache.harmony.xnet.provider.jsse.SSLParametersImpl
-keep class io.github.muntashirakon.crypto.spake2.** { *; }
