#include <jni.h>
#include <fcntl.h>
#include <signal.h>
#include <unistd.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <cerrno>
#include <cstring>
#include <string>
#include <vector>
#include <android/log.h>

#define LOG_TAG "AetherVM-Launcher"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::vector<std::string> toStringVector(JNIEnv* env, jobjectArray arr) {
    std::vector<std::string> out;
    if (arr == nullptr) return out;
    const jsize count = env->GetArrayLength(arr);
    out.reserve(static_cast<size_t>(count));
    for (jsize i = 0; i < count; ++i) {
        auto jstr = static_cast<jstring>(env->GetObjectArrayElement(arr, i));
        if (jstr == nullptr) continue;
        const char* chars = env->GetStringUTFChars(jstr, nullptr);
        if (chars != nullptr) {
            out.emplace_back(chars);
            env->ReleaseStringUTFChars(jstr, chars);
        }
        env->DeleteLocalRef(jstr);
    }
    return out;
}

void writeAll(int fd, const char* data, size_t len) {
    size_t offset = 0;
    while (offset < len) {
        const ssize_t n = write(fd, data + offset, len - offset);
        if (n <= 0) break;
        offset += static_cast<size_t>(n);
    }
}

} // namespace

extern "C" {

/**
 * Forks and execve()s a native child (e.g. libqemu_system_aarch64.so) while:
 *  - Redirecting child stdout + stderr into a merged pipe returned to Kotlin.
 *  - Redirecting child stdin to /dev/null.
 *  - Dup2'ing requested parent SAF file descriptors onto deterministic target FDs
 *    (inheritTargetFds[i] = inheritSourceFds[i]) with O_CLOEXEC cleared so QEMU
 *    can open zero-copy raw ISOs via /proc/self/fd/<targetFd> without root.
 *
 * Returns IntArray[3]: { childPid, outputPipeReadFd, errnoOrZero }
 */
JNIEXPORT jintArray JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeLaunchWithFds(
    JNIEnv* env,
    jclass,
    jobjectArray jArgv,
    jobjectArray jEnvp,
    jstring jWorkDir,
    jintArray jSourceFds,
    jintArray jTargetFds
) {
    jint result[3] = { -1, -1, 0 };
    auto makeResult = [&]() -> jintArray {
        jintArray arr = env->NewIntArray(3);
        if (arr != nullptr) {
            env->SetIntArrayRegion(arr, 0, 3, result);
        }
        return arr;
    };

    const auto argvStrings = toStringVector(env, jArgv);
    if (argvStrings.empty()) {
        result[2] = EINVAL;
        return makeResult();
    }
    const auto envpStrings = toStringVector(env, jEnvp);

    std::string workDir;
    if (jWorkDir != nullptr) {
        const char* chars = env->GetStringUTFChars(jWorkDir, nullptr);
        if (chars != nullptr) {
            workDir = chars;
            env->ReleaseStringUTFChars(jWorkDir, chars);
        }
    }

    std::vector<int> srcFds;
    std::vector<int> dstFds;
    if (jSourceFds != nullptr && jTargetFds != nullptr) {
        const jsize srcLen = env->GetArrayLength(jSourceFds);
        const jsize dstLen = env->GetArrayLength(jTargetFds);
        if (srcLen != dstLen) {
            result[2] = EINVAL;
            return makeResult();
        }
        srcFds.resize(static_cast<size_t>(srcLen));
        dstFds.resize(static_cast<size_t>(dstLen));
        if (srcLen > 0) {
            env->GetIntArrayRegion(jSourceFds, 0, srcLen, srcFds.data());
            env->GetIntArrayRegion(jTargetFds, 0, dstLen, dstFds.data());
        }
    }

    int outPipe[2] = { -1, -1 };
    if (pipe2(outPipe, O_CLOEXEC) != 0) {
        result[2] = errno;
        return makeResult();
    }

    // Build null-terminated C pointer arrays BEFORE fork() so child stays async-signal-safe.
    std::vector<char*> argvPtrs;
    argvPtrs.reserve(argvStrings.size() + 1);
    for (const auto& s : argvStrings) {
        argvPtrs.push_back(const_cast<char*>(s.c_str()));
    }
    argvPtrs.push_back(nullptr);

    std::vector<char*> envpPtrs;
    envpPtrs.reserve(envpStrings.size() + 1);
    for (const auto& s : envpStrings) {
        envpPtrs.push_back(const_cast<char*>(s.c_str()));
    }
    envpPtrs.push_back(nullptr);

    const pid_t pid = fork();
    if (pid < 0) {
        const int savedErr = errno;
        close(outPipe[0]);
        close(outPipe[1]);
        result[2] = savedErr;
        return makeResult();
    }

    if (pid == 0) {
        // Child process: isolate session and wire stdio.
        setsid();
        close(outPipe[0]);
        dup2(outPipe[1], STDOUT_FILENO);
        dup2(outPipe[1], STDERR_FILENO);
        close(outPipe[1]);

        const int devNull = open("/dev/null", O_RDONLY);
        if (devNull >= 0) {
            dup2(devNull, STDIN_FILENO);
            if (devNull > STDERR_FILENO) close(devNull);
        }

        // Stage SAF descriptors safely so an earlier dup2(src, dst) never clobbers a later src.
        std::vector<int> stagedFds;
        stagedFds.reserve(srcFds.size());
        for (size_t i = 0; i < srcFds.size(); ++i) {
            const int src = srcFds[i];
            if (src < 0) {
                stagedFds.push_back(-1);
                continue;
            }
            const int duped = fcntl(src, F_DUPFD_CLOEXEC, 64);
            if (duped < 0) {
                const char* msg = "AetherVM-Launcher: F_DUPFD_CLOEXEC failed for SAF FD\n";
                writeAll(STDERR_FILENO, msg, std::strlen(msg));
                _exit(126);
            }
            stagedFds.push_back(duped);
        }

        for (size_t i = 0; i < stagedFds.size(); ++i) {
            const int src = stagedFds[i];
            const int dst = dstFds[i];
            if (src < 0 || dst <= STDERR_FILENO) continue;
            if (src != dst) {
                if (dup2(src, dst) < 0) {
                    const char* msg = "AetherVM-Launcher: dup2 failed for SAF FD\n";
                    writeAll(STDERR_FILENO, msg, std::strlen(msg));
                    _exit(126);
                }
                close(src);
            }
            // Clear FD_CLOEXEC so execve() preserves the inherited ISO/media descriptor.
            const int flags = fcntl(dst, F_GETFD);
            if (flags >= 0) {
                fcntl(dst, F_SETFD, flags & ~FD_CLOEXEC);
            }
        }

        if (!workDir.empty()) {
            chdir(workDir.c_str());
        }

        execve(argvPtrs[0], argvPtrs.data(), envpPtrs.data());

        // execve failed — write diagnostic directly to merged stderr pipe.
        const int err = errno;
        const char* prefix = "AetherVM-Launcher: execve failed: ";
        writeAll(STDERR_FILENO, prefix, std::strlen(prefix));
        const char* detail = strerror(err);
        writeAll(STDERR_FILENO, detail, std::strlen(detail));
        writeAll(STDERR_FILENO, "\n", 1);
        _exit(127);
    }

    // Parent process.
    close(outPipe[1]);
    LOGI("Spawned child pid=%d exec=%s", static_cast<int>(pid), argvStrings[0].c_str());
    result[0] = static_cast<jint>(pid);
    result[1] = static_cast<jint>(outPipe[0]);
    result[2] = 0;
    return makeResult();
}

/**
 * Waits for child process state change.
 * Returns:
 *   -1 : still running (only when noHang == true)
 *   -2 : waitpid error
 * >= 0 : exit code (0..255) or 128 + signal if killed by signal
 */
JNIEXPORT jint JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeWaitPid(
    JNIEnv*,
    jclass,
    jint pid,
    jboolean noHang
) {
    if (pid <= 0) return -2;
    int status = 0;
    const int opts = noHang ? WNOHANG : 0;
    pid_t rc;
    do {
        rc = waitpid(static_cast<pid_t>(pid), &status, opts);
    } while (rc < 0 && errno == EINTR);

    if (rc == 0) return -1;
    if (rc < 0) return -2;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeSendSignal(
    JNIEnv*,
    jclass,
    jint pid,
    jint sig
) {
    if (pid <= 0) return -EINVAL;
    if (kill(static_cast<pid_t>(pid), sig) != 0) {
        return -errno;
    }
    return 0;
}

} // extern "C"
