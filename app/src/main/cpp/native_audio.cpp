#include <jni.h>
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#include <cerrno>
#include <cstdint>
#include <cstring>
#include <algorithm>
#include <atomic>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#define LOG_TAG "AetherVM-Audio"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

constexpr int32_t kSampleRate = 48000;
constexpr int32_t kChannels = 2;
constexpr size_t kWavHeaderBytes = 44;
constexpr size_t kRingCapacitySamples = kSampleRate * kChannels / 2; // 500 ms stereo cap

struct AudioEngine {
    std::atomic<bool> running{false};
    std::atomic<bool> muted{false};
    std::thread readerThread;

    AAudioStream* stream = nullptr;
    std::mutex streamMutex;

    std::mutex ringMutex;
    std::vector<int16_t> ring;
    size_t readPos = 0;
    size_t writePos = 0;
    size_t count = 0;

    std::mutex labelMutex;
    std::string backendLabel = "Off";

    void resetRing() {
        std::lock_guard<std::mutex> lock(ringMutex);
        ring.assign(kRingCapacitySamples, 0);
        readPos = 0;
        writePos = 0;
        count = 0;
    }

    void pushSamples(const int16_t* samples, size_t sampleCount) {
        std::lock_guard<std::mutex> lock(ringMutex);
        if (ring.empty()) return;
        for (size_t i = 0; i < sampleCount; ++i) {
            ring[writePos] = samples[i];
            writePos = (writePos + 1) % kRingCapacitySamples;
            if (count == kRingCapacitySamples) {
                readPos = (readPos + 1) % kRingCapacitySamples; // Drop oldest on overrun
            } else {
                ++count;
            }
        }
    }

    void popSamples(int16_t* dst, size_t sampleCount) {
        if (muted.load(std::memory_order_relaxed)) {
            std::memset(dst, 0, sampleCount * sizeof(int16_t));
            std::lock_guard<std::mutex> lock(ringMutex);
            // Drain ring softly while muted so unmuting resumes live audio immediately
            const size_t drop = std::min(count, sampleCount);
            readPos = (readPos + drop) % kRingCapacitySamples;
            count -= drop;
            return;
        }
        std::lock_guard<std::mutex> lock(ringMutex);
        const size_t available = std::min(count, sampleCount);
        for (size_t i = 0; i < available; ++i) {
            dst[i] = ring[readPos];
            readPos = (readPos + 1) % kRingCapacitySamples;
        }
        count -= available;
        if (available < sampleCount) {
            std::memset(dst + available, 0, (sampleCount - available) * sizeof(int16_t));
        }
    }

    void setLabel(const std::string& label) {
        std::lock_guard<std::mutex> lock(labelMutex);
        backendLabel = label;
    }

    bool openAAudio(int burstMultiplier) {
        AAudioStreamBuilder* builder = nullptr;
        if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK || !builder) {
            return false;
        }
        AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
        AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
        AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
        AAudioStreamBuilder_setSampleRate(builder, kSampleRate);
        AAudioStreamBuilder_setChannelCount(builder, kChannels);
        AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
        AAudioStreamBuilder_setDataCallback(
            builder,
            [](AAudioStream*, void* userData, void* audioData, int32_t numFrames) -> aaudio_data_callback_result_t {
                auto* self = static_cast<AudioEngine*>(userData);
                self->popSamples(static_cast<int16_t*>(audioData), static_cast<size_t>(numFrames) * kChannels);
                return AAUDIO_CALLBACK_RESULT_CONTINUE;
            },
            this
        );

        std::lock_guard<std::mutex> lock(streamMutex);
        const aaudio_result_t res = AAudioStreamBuilder_openStream(builder, &stream);
        AAudioStreamBuilder_delete(builder);
        if (res != AAUDIO_OK || !stream) {
            LOGW("AAudio openStream failed (%d)", res);
            stream = nullptr;
            return false;
        }

        const int32_t burst = AAudioStream_getFramesPerBurst(stream);
        if (burst > 0) {
            AAudioStream_setBufferSizeInFrames(stream, burst * std::clamp(burstMultiplier, 2, 16));
        }
        const aaudio_result_t startRes = AAudioStream_requestStart(stream);
        if (startRes != AAUDIO_OK) {
            AAudioStream_close(stream);
            stream = nullptr;
            return false;
        }
        LOGI("AAudio low-latency stream active (%d Hz, burst=%d x %d)", kSampleRate, burst, burstMultiplier);
        return true;
    }

    void closeAAudio() {
        std::lock_guard<std::mutex> lock(streamMutex);
        if (stream != nullptr) {
            AAudioStream_requestStop(stream);
            AAudioStream_close(stream);
            stream = nullptr;
        }
    }

    void fifoReaderLoop(const std::string& fifoPath) {
        if (mkfifo(fifoPath.c_str(), 0600) != 0 && errno != EEXIST) {
            LOGW("mkfifo failed for %s: %s", fifoPath.c_str(), strerror(errno));
            setLabel("FIFO Error");
            return;
        }

        // Open read+write non-blocking avoid hanging before QEMU opens the writer end
        const int fd = open(fifoPath.c_str(), O_RDWR | O_NONBLOCK);
        if (fd < 0) {
            LOGW("open FIFO failed: %s", strerror(errno));
            setLabel("FIFO Error");
            return;
        }

        bool skippedHeader = false;
        size_t headerSeen = 0;
        std::vector<uint8_t> buf(4096);

        while (running.load()) {
            const ssize_t n = read(fd, buf.data(), buf.size());
            if (n > 0) {
                size_t off = 0;
                if (!skippedHeader) {
                    const size_t need = kWavHeaderBytes - headerSeen;
                    const size_t take = std::min(need, static_cast<size_t>(n));
                    headerSeen += take;
                    off += take;
                    if (headerSeen >= kWavHeaderBytes) skippedHeader = true;
                }
                const size_t pcmBytes = static_cast<size_t>(n) - off;
                const size_t sampleCount = pcmBytes / sizeof(int16_t);
                if (sampleCount > 0) {
                    pushSamples(reinterpret_cast<const int16_t*>(buf.data() + off), sampleCount);
                }
            } else if (n == 0 || errno == EAGAIN || errno == EWOULDBLOCK) {
                usleep(4000); // 4 ms poll keep CPU tiny on idle guest
            } else if (errno != EINTR) {
                break;
            }
        }
        close(fd);
    }
};

AudioEngine gAudio;

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeAudioStart(
    JNIEnv* env, jclass, jstring jFifoPath, jint burstMultiplier
) {
    const char* raw = env->GetStringUTFChars(jFifoPath, nullptr);
    std::string path = raw ? raw : "";
    if (raw) env->ReleaseStringUTFChars(jFifoPath, raw);
    if (path.empty()) return JNI_FALSE;

    gAudio.running.store(false);
    if (gAudio.readerThread.joinable()) gAudio.readerThread.join();
    gAudio.closeAAudio();
    gAudio.resetRing();

    // Create FIFO synchronously so QEMU's -audiodev wav finds it immediately on launch
    unlink(path.c_str());
    if (mkfifo(path.c_str(), 0600) != 0 && errno != EEXIST) {
        LOGW("mkfifo failed for %s: %s", path.c_str(), strerror(errno));
        gAudio.setLabel("FIFO Error");
        return JNI_FALSE;
    }

    const bool aaudioOk = gAudio.openAAudio(burstMultiplier);
    gAudio.setLabel(aaudioOk ? "AAudio 48kHz" : "Audio Unavailable");
    if (!aaudioOk) return JNI_FALSE;

    gAudio.running.store(true);
    gAudio.readerThread = std::thread([path]() { gAudio.fifoReaderLoop(path); });
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeAudioStop(JNIEnv*, jclass) {
    gAudio.running.store(false);
    if (gAudio.readerThread.joinable()) {
        gAudio.readerThread.join();
    }
    gAudio.closeAAudio();
    gAudio.setLabel("Off");
}

JNIEXPORT void JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeAudioSetMuted(JNIEnv*, jclass, jboolean muted) {
    gAudio.muted.store(muted == JNI_TRUE, std::memory_order_relaxed);
}

JNIEXPORT jstring JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeAudioGetBackend(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lock(gAudio.labelMutex);
    return env->NewStringUTF(gAudio.backendLabel.c_str());
}

} // extern "C"
