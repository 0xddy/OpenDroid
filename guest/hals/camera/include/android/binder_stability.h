#pragma once
/* Present in Android's runtime libbinder_ndk.so (API 30+), omitted from NDK public headers. */
#include <android/binder_ibinder.h>
#ifdef __cplusplus
extern "C" {
#endif
void AIBinder_markVintfStability(AIBinder* binder);
#ifdef __cplusplus
}
#endif
