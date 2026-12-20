#include <jni.h>
#include <fcntl.h>
#include <unistd.h>
#include <sys/ioctl.h>
#include <sys/auxv.h>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>
#include <algorithm>
#include <fstream>
#include <android/log.h>

#if defined(__aarch64__)
#include <asm/hwcap.h>
#endif

#define LOG_TAG "AetherVM-Native"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

// Linux KVM ioctl: _IO(KVMIO=0xAE, 0x00)
static constexpr unsigned long kKvmGetApiVersion = 0xAE00UL;

namespace {

long readLongFromFile(const std::string& path) {
    std::ifstream file(path);
    if (!file.is_open()) {
        return -1;
    }
    long value = -1;
    file >> value;
    return file.fail() ? -1 : value;
}

std::string detectArmFeatures() {
#if defined(__aarch64__)
    const unsigned long hwcap = getauxval(AT_HWCAP);
    const unsigned long hwcap2 = getauxval(AT_HWCAP2);
    std::vector<std::string> flags;

    auto addIf = [&](unsigned long cap, unsigned long bit, const char* name) {
        if ((cap & bit) != 0) {
            flags.emplace_back(name);
        }
    };

#ifdef HWCAP_AES
    addIf(hwcap, HWCAP_AES, "aes");
#endif
#ifdef HWCAP_PMULL
    addIf(hwcap, HWCAP_PMULL, "pmull");
#endif
#ifdef HWCAP_SHA2
    addIf(hwcap, HWCAP_SHA2, "sha2");
#endif
#ifdef HWCAP_ATOMICS
    addIf(hwcap, HWCAP_ATOMICS, "lse");
#endif
#ifdef HWCAP_FPHP
    addIf(hwcap, HWCAP_FPHP, "fp16");
#endif
#ifdef HWCAP_ASIMDDP
    addIf(hwcap, HWCAP_ASIMDDP, "dotprod");
#endif
#ifdef HWCAP_SVE
    addIf(hwcap, HWCAP_SVE, "sve");
#endif
#ifdef HWCAP2_I8MM
    addIf(hwcap2, HWCAP2_I8MM, "i8mm");
#endif
#ifdef HWCAP2_BF16
    addIf(hwcap2, HWCAP2_BF16, "bf16");
#endif

    std::string out;
    for (size_t i = 0; i < flags.size(); ++i) {
        if (i > 0) out += ' ';
        out += flags[i];
    }
    return out.empty() ? "arm64-base" : out;
#else
    return "non-arm64";
#endif
}

} // namespace

extern "C" {

// Returns:
//   >= 12 : /dev/kvm accessible and returned valid KVM API version
//      0  : /dev/kvm does not exist
//    < 0  : -errno (e.g. -EACCES / -EPERM on non-rooted SELinux devices)
JNIEXPORT jint JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeProbeKvm(JNIEnv*, jclass) {
    const char* kvmPath = "/dev/kvm";
    if (access(kvmPath, F_OK) != 0) {
        return 0;
    }
    const int fd = open(kvmPath, O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        return -errno;
    }
    const int apiVersion = ioctl(fd, kKvmGetApiVersion, 0);
    const int savedErr = errno;
    close(fd);
    if (apiVersion < 0) {
        return -savedErr;
    }
    LOGI("KVM detected with API version %d", apiVersion);
    return apiVersion;
}

// Returns IntArray[3]: { totalOnlineCores, performanceCores, maxFreqMhz }
JNIEXPORT jintArray JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeGetCpuTopology(JNIEnv* env, jclass) {
    long online = sysconf(_SC_NPROCESSORS_ONLN);
    if (online < 1) online = 1;

    std::vector<long> maxFreqsKHz;
    maxFreqsKHz.reserve(static_cast<size_t>(online));
    long globalMaxKHz = 0;

    for (long i = 0; i < online; ++i) {
        const std::string freqPath =
            "/sys/devices/system/cpu/cpu" + std::to_string(i) + "/cpufreq/cpuinfo_max_freq";
        const long khz = readLongFromFile(freqPath);
        if (khz > 0) {
            maxFreqsKHz.push_back(khz);
            globalMaxKHz = std::max(globalMaxKHz, khz);
        }
    }

    int perfCores = 0;
    if (globalMaxKHz > 0) {
        // Consider cores at >= 75% of peak cluster frequency as performance/big cores
        const long threshold = (globalMaxKHz * 3) / 4;
        for (long khz : maxFreqsKHz) {
            if (khz >= threshold) {
                ++perfCores;
            }
        }
    }
    if (perfCores == 0) {
        perfCores = static_cast<int>(std::max(1L, online / 2));
    }

    const int maxFreqMhz = static_cast<int>(globalMaxKHz / 1000L);
    jint result[3] = {
        static_cast<jint>(online),
        static_cast<jint>(perfCores),
        static_cast<jint>(maxFreqMhz)
    };

    jintArray array = env->NewIntArray(3);
    if (array != nullptr) {
        env->SetIntArrayRegion(array, 0, 3, result);
    }
    return array;
}

JNIEXPORT jstring JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeGetArmFeatures(JNIEnv* env, jclass) {
    const std::string features = detectArmFeatures();
    return env->NewStringUTF(features.c_str());
}

JNIEXPORT jint JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeGetPageSize(JNIEnv*, jclass) {
    const long pageSize = sysconf(_SC_PAGESIZE);
    return pageSize > 0 ? static_cast<jint>(pageSize) : 4096;
}

} // extern "C"
