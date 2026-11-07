#include <jni.h>
#include "llama.h"

extern "C" JNIEXPORT jstring JNICALL
Java_com_anurag_jack_NativeSmokeTest_check(JNIEnv *env, jobject) {
    // Invoking upstream code verifies linkage, not just our JNI shim.
    const bool mmap_supported = llama_supports_mmap();
    return env->NewStringUTF(mmap_supported
        ? "JACK native OK: llama.cpp mmap supported"
        : "JACK native OK: llama.cpp mmap unavailable");
}
