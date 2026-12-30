// Baseline ARMv8-A CPU feature probe for ZONOS3-Mini (ARMv9.2 SME2 + SVE2 + I8MM + BF16 + FP16 + DotProd).
// MUST be compiled with -march=armv8-a (no SVE/SME instructions) so probing on older arm64 CPUs
// returns JNI_FALSE cleanly instead of triggering SIGILL.
#include <jni.h>
#include <stdint.h>

#if defined(__aarch64__) && defined(__linux__)
#include <sys/auxv.h>

// Stable Linux arm64 AT_HWCAP / AT_HWCAP2 bit positions (asm/hwcap.h).
#ifndef HWCAP_FPHP
#define HWCAP_FPHP      (1ULL << 9)
#endif
#ifndef HWCAP_ASIMDHP
#define HWCAP_ASIMDHP   (1ULL << 10)
#endif
#ifndef HWCAP_ASIMDDP
#define HWCAP_ASIMDDP   (1ULL << 20)
#endif
#ifndef HWCAP_SVE
#define HWCAP_SVE       (1ULL << 22)
#endif
#ifndef HWCAP2_SVE2
#define HWCAP2_SVE2     (1ULL << 1)
#endif
#ifndef HWCAP2_I8MM
#define HWCAP2_I8MM     (1ULL << 13)
#endif
#ifndef HWCAP2_BF16
#define HWCAP2_BF16     (1ULL << 14)
#endif
#ifndef HWCAP2_SME
#define HWCAP2_SME      (1ULL << 23)
#endif
#ifndef HWCAP2_SME2
#define HWCAP2_SME2     (1ULL << 37)
#endif

JNIEXPORT jboolean JNICALL
Java_dev_mandel_layer_inference_tts_Zonos3Native_nativeHasRequiredCpuFeatures(
        JNIEnv * env, jclass clazz) {
    (void)env;
    (void)clazz;
    const uint64_t hwcap = (uint64_t)getauxval(AT_HWCAP);
    const uint64_t hwcap2 = (uint64_t)getauxval(AT_HWCAP2);
    const uint64_t need1 = HWCAP_FPHP | HWCAP_ASIMDHP | HWCAP_ASIMDDP | HWCAP_SVE;
    const uint64_t need2 = HWCAP2_SVE2 | HWCAP2_I8MM | HWCAP2_BF16 | HWCAP2_SME | HWCAP2_SME2;
    return ((hwcap & need1) == need1 && (hwcap2 & need2) == need2) ? JNI_TRUE : JNI_FALSE;
}
#else
JNIEXPORT jboolean JNICALL
Java_dev_mandel_layer_inference_tts_Zonos3Native_nativeHasRequiredCpuFeatures(
        JNIEnv * env, jclass clazz) {
    (void)env;
    (void)clazz;
    return JNI_FALSE;
}
#endif
