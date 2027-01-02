/* Kaisoku: shared JNI caches now follow library lifetime (quickjs-kt PR #274, v1.1.1). */
#ifndef QJS_KT_JNI_GLOBALS_H
#define QJS_KT_JNI_GLOBALS_H

#include "jni.h"

void cache_java_vm(JNIEnv *env);

JNIEnv *get_jni_env();

#endif //QJS_KT_JNI_GLOBALS_H
