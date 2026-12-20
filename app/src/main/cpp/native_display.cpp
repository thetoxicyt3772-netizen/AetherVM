#include <jni.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>
#include <cerrno>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#define LOG_TAG "AetherVM-Display"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr int32_t kEncRaw = 0;
constexpr int32_t kEncCopyRect = 1;
constexpr int32_t kEncDesktopSize = -223;

constexpr uint8_t kMsgSetPixelFormat = 0;
constexpr uint8_t kMsgSetEncodings = 2;
constexpr uint8_t kMsgFbUpdateRequest = 3;
constexpr uint8_t kMsgKeyEvent = 4;
constexpr uint8_t kMsgPointerEvent = 5;

enum class RenderMode : int {
    Disconnected = 0,
    Gles3 = 1,
    SoftwareBlit = 2
};

inline uint16_t readU16BE(const uint8_t* p) {
    return static_cast<uint16_t>((p[0] << 8) | p[1]);
}
inline uint32_t readU32BE(const uint8_t* p) {
    return (static_cast<uint32_t>(p[0]) << 24) |
           (static_cast<uint32_t>(p[1]) << 16) |
           (static_cast<uint32_t>(p[2]) << 8) |
           static_cast<uint32_t>(p[3]);
}
inline int32_t readS32BE(const uint8_t* p) {
    return static_cast<int32_t>(readU32BE(p));
}
inline void putU16BE(uint8_t* p, uint16_t v) {
    p[0] = static_cast<uint8_t>((v >> 8) & 0xFF);
    p[1] = static_cast<uint8_t>(v & 0xFF);
}
inline void putU32BE(uint8_t* p, uint32_t v) {
    p[0] = static_cast<uint8_t>((v >> 24) & 0xFF);
    p[1] = static_cast<uint8_t>((v >> 16) & 0xFF);
    p[2] = static_cast<uint8_t>((v >> 8) & 0xFF);
    p[3] = static_cast<uint8_t>(v & 0xFF);
}

bool readExact(int fd, uint8_t* buf, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t n = recv(fd, buf + off, len - off, 0);
        if (n <= 0) {
            if (n < 0 && errno == EINTR) continue;
            return false;
        }
        off += static_cast<size_t>(n);
    }
    return true;
}

bool writeExact(int fd, const uint8_t* buf, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t n = send(fd, buf + off, len - off, MSG_NOSIGNAL);
        if (n <= 0) {
            if (n < 0 && errno == EINTR) continue;
            return false;
        }
        off += static_cast<size_t>(n);
    }
    return true;
}

const char* kVertexShader = R"(#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
uniform vec2 uScale;
uniform vec2 uOffset;
out vec2 vUv;
void main() {
    gl_Position = vec4(aPos * uScale + uOffset, 0.0, 1.0);
    vUv = aUv;
}
)";

const char* kFragmentShader = R"(#version 300 es
precision mediump float;
in vec2 vUv;
uniform sampler2D uTex;
out vec4 fragColor;
void main() {
    fragColor = vec4(texture(uTex, vUv).rgb, 1.0);
}
)";

GLuint compileShader(GLenum type, const char* src) {
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &src, nullptr);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[512] = {};
        glGetShaderInfoLog(s, sizeof(log), nullptr, log);
        LOGE("Shader compile error: %s", log);
        glDeleteShader(s);
        return 0;
    }
    return s;
}

struct DisplayState {
    std::mutex fbMutex;
    std::vector<uint8_t> framebuffer;
    int fbWidth = 0;
    int fbHeight = 0;
    bool fbResized = false;
    bool hasDirty = false;
    int dirtyX0 = 0, dirtyY0 = 0, dirtyX1 = 0, dirtyY1 = 0;

    std::mutex socketWriteMutex;
    std::atomic<int> rfbFd{-1};
    std::atomic<bool> running{false};
    std::thread rfbThread;

    std::mutex surfaceMutex;
    ANativeWindow* window = nullptr;
    int surfaceW = 0;
    int surfaceH = 0;
    bool surfaceChanged = false;

    // EGL / GLES3 state (only touched from render thread under surfaceMutex)
    EGLDisplay eglDisplay = EGL_NO_DISPLAY;
    EGLContext eglContext = EGL_NO_CONTEXT;
    EGLSurface eglSurface = EGL_NO_SURFACE;
    GLuint program = 0;
    GLuint texture = 0;
    GLint uScaleLoc = -1;
    GLint uOffsetLoc = -1;
    int texW = 0;
    int texH = 0;

    std::atomic<int> renderMode{static_cast<int>(RenderMode::Disconnected)};
    std::string fallbackReason;
    std::mutex infoMutex;

    // Viewport transform (protected by atomic floats)
    std::atomic<float> zoom{1.0f};
    std::atomic<float> panX{0.0f};
    std::atomic<float> panY{0.0f};
    std::atomic<int> targetAspectW{0};
    std::atomic<int> targetAspectH{0};

    // Real measured FPS & frame-pacing counters (zero hardcoded values)
    std::mutex statsMutex;
    float measuredGuestFps = 0.0f;
    float measuredHostFps = 0.0f;
    float measuredFrameMs = 0.0f;
    float measuredJitterMs = 0.0f;

    // Guest window state: touched ONLY on rfbThread (or in nativeDisplayStop after join)
    uint64_t guestCommitsInWindow = 0;
    int64_t guestWindowStartNs = 0;

    // Host window & pacing state: touched ONLY on render thread under surfaceMutex
    uint64_t hostFramesInWindow = 0;
    int64_t hostWindowStartNs = 0;
    int64_t lastHostFrameNs = 0;
    float prevHostDeltaMs = 0.0f;
    double frameDeltaSumMs = 0.0;
    double frameJitterSumMs = 0.0;
    uint32_t frameDeltaSamples = 0;
    uint32_t frameJitterSamples = 0;

    static float sanitizeFinite(float v) {
        return std::isfinite(v) ? v : 0.0f;
    }

    void markDirty(int x, int y, int w, int h) {
        if (w <= 0 || h <= 0) return;
        if (!hasDirty) {
            dirtyX0 = x; dirtyY0 = y;
            dirtyX1 = x + w; dirtyY1 = y + h;
            hasDirty = true;
        } else {
            dirtyX0 = std::min(dirtyX0, x);
            dirtyY0 = std::min(dirtyY0, y);
            dirtyX1 = std::max(dirtyX1, x + w);
            dirtyY1 = std::max(dirtyY1, y + h);
        }
    }

    // Called ONLY on rfbThread.
    void recordGuestCommit() {
        ++guestCommitsInWindow;
        const int64_t now = std::chrono::duration_cast<std::chrono::nanoseconds>(
            std::chrono::steady_clock::now().time_since_epoch()).count();
        if (guestWindowStartNs == 0) {
            guestWindowStartNs = now;
            return;
        }
        const int64_t elapsedNs = now - guestWindowStartNs;
        if (elapsedNs >= 500000000LL) { // 500 ms rolling window
            const float sec = static_cast<float>(elapsedNs) / 1e9f;
            const float fps = (sec > 0.0f) ? (static_cast<float>(guestCommitsInWindow) / sec) : 0.0f;
            guestCommitsInWindow = 0;
            guestWindowStartNs = now;
            std::lock_guard<std::mutex> lock(statsMutex);
            measuredGuestFps = sanitizeFinite(fps);
        }
    }

    // Called ONLY on render thread under surfaceMutex.
    void recordHostFramePresented() {
        const int64_t now = std::chrono::duration_cast<std::chrono::nanoseconds>(
            std::chrono::steady_clock::now().time_since_epoch()).count();
        if (lastHostFrameNs > 0) {
            const float deltaMs = static_cast<float>(now - lastHostFrameNs) / 1e6f;
            if (deltaMs > 0.0f && deltaMs < 1000.0f) {
                frameDeltaSumMs += deltaMs;
                ++frameDeltaSamples;
                if (prevHostDeltaMs > 0.0f) {
                    frameJitterSumMs += std::fabs(deltaMs - prevHostDeltaMs);
                    ++frameJitterSamples;
                }
                prevHostDeltaMs = deltaMs;
            }
        }
        lastHostFrameNs = now;
        ++hostFramesInWindow;

        if (hostWindowStartNs == 0) {
            hostWindowStartNs = now;
            return;
        }
        const int64_t elapsedNs = now - hostWindowStartNs;
        if (elapsedNs >= 500000000LL) { // 500 ms rolling window
            const float sec = static_cast<float>(elapsedNs) / 1e9f;
            const float fps = (sec > 0.0f) ? (static_cast<float>(hostFramesInWindow) / sec) : 0.0f;
            const float avgMs = (frameDeltaSamples > 0)
                ? static_cast<float>(frameDeltaSumMs / frameDeltaSamples)
                : 0.0f;
            const float jitMs = (frameJitterSamples > 0)
                ? static_cast<float>(frameJitterSumMs / frameJitterSamples)
                : 0.0f;

            hostFramesInWindow = 0;
            hostWindowStartNs = now;
            frameDeltaSumMs = 0.0;
            frameDeltaSamples = 0;
            frameJitterSumMs = 0.0;
            frameJitterSamples = 0;

            std::lock_guard<std::mutex> lock(statsMutex);
            measuredHostFps = sanitizeFinite(fps);
            measuredFrameMs = sanitizeFinite(avgMs);
            measuredJitterMs = sanitizeFinite(jitMs);
        }
    }

    // Must be called under surfaceMutex.
    void resetHostCounters() {
        hostFramesInWindow = 0;
        hostWindowStartNs = 0;
        lastHostFrameNs = 0;
        prevHostDeltaMs = 0.0f;
        frameDeltaSumMs = 0.0;
        frameJitterSumMs = 0.0;
        frameDeltaSamples = 0;
        frameJitterSamples = 0;
        std::lock_guard<std::mutex> lock(statsMutex);
        measuredHostFps = 0.0f;
        measuredFrameMs = 0.0f;
        measuredJitterMs = 0.0f;
    }

    // Must be called only after rfbThread has been joined (or before it starts).
    void resetGuestCounters() {
        guestCommitsInWindow = 0;
        guestWindowStartNs = 0;
        std::lock_guard<std::mutex> lock(statsMutex);
        measuredGuestFps = 0.0f;
    }

    void teardownEgl() {
        if (eglDisplay != EGL_NO_DISPLAY) {
            eglMakeCurrent(eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            if (texture != 0) { glDeleteTextures(1, &texture); texture = 0; }
            if (program != 0) { glDeleteProgram(program); program = 0; }
            if (eglSurface != EGL_NO_SURFACE) { eglDestroySurface(eglDisplay, eglSurface); eglSurface = EGL_NO_SURFACE; }
            if (eglContext != EGL_NO_CONTEXT) { eglDestroyContext(eglDisplay, eglContext); eglContext = EGL_NO_CONTEXT; }
            eglTerminate(eglDisplay);
            eglDisplay = EGL_NO_DISPLAY;
        }
        texW = 0;
        texH = 0;
        resetHostCounters();
    }

    bool initEglForWindow(ANativeWindow* win) {
        teardownEgl();
        eglDisplay = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL_NO_DISPLAY) return false;
        EGLint maj = 0, min = 0;
        if (!eglInitialize(eglDisplay, &maj, &min)) return false;

        const EGLint cfgAttribs[] = {
            EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
            EGL_NONE
        };
        EGLConfig config = nullptr;
        EGLint numConfigs = 0;
        if (!eglChooseConfig(eglDisplay, cfgAttribs, &config, 1, &numConfigs) || numConfigs < 1) {
            return false;
        }

        EGLint format = 0;
        eglGetConfigAttrib(eglDisplay, config, EGL_NATIVE_VISUAL_ID, &format);
        ANativeWindow_setBuffersGeometry(win, 0, 0, format);

        const EGLint ctxAttribs[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };
        eglContext = eglCreateContext(eglDisplay, config, EGL_NO_CONTEXT, ctxAttribs);
        if (eglContext == EGL_NO_CONTEXT) return false;

        eglSurface = eglCreateWindowSurface(eglDisplay, config, win, nullptr);
        if (eglSurface == EGL_NO_SURFACE) return false;

        if (!eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return false;

        GLuint vs = compileShader(GL_VERTEX_SHADER, kVertexShader);
        GLuint fs = compileShader(GL_FRAGMENT_SHADER, kFragmentShader);
        if (!vs || !fs) {
            if (vs) glDeleteShader(vs);
            if (fs) glDeleteShader(fs);
            return false;
        }
        program = glCreateProgram();
        glAttachShader(program, vs);
        glAttachShader(program, fs);
        glLinkProgram(program);
        glDeleteShader(vs);
        glDeleteShader(fs);

        GLint linked = 0;
        glGetProgramiv(program, GL_LINK_STATUS, &linked);
        if (!linked) return false;

        uScaleLoc = glGetUniformLocation(program, "uScale");
        uOffsetLoc = glGetUniformLocation(program, "uOffset");

        glGenTextures(1, &texture);
        glBindTexture(GL_TEXTURE_2D, texture);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);

        eglSwapInterval(eglDisplay, 0); // Choreographer paces swaps on exact vsync
        LOGI("GLES 3.x display compositor initialized (EGL %d.%d)", maj, min);
        return true;
    }

    bool sendFbUpdateRequest(int fd, bool incremental, uint16_t w, uint16_t h) {
        uint8_t msg[10] = {};
        msg[0] = kMsgFbUpdateRequest;
        msg[1] = incremental ? 1 : 0;
        putU16BE(msg + 2, 0);
        putU16BE(msg + 4, 0);
        putU16BE(msg + 6, w);
        putU16BE(msg + 8, h);
        std::lock_guard<std::mutex> lock(socketWriteMutex);
        return writeExact(fd, msg, sizeof(msg));
    }

    void rfbLoop(const std::string& socketPath) {
        while (running.load()) {
            int fd = socket(AF_UNIX, SOCK_STREAM, 0);
            if (fd < 0) {
                usleep(250000);
                continue;
            }
            struct sockaddr_un addr{};
            addr.sun_family = AF_UNIX;
            if (socketPath.size() >= sizeof(addr.sun_path)) {
                close(fd);
                LOGE("VNC socket path too long: %s", socketPath.c_str());
                return;
            }
            std::strncpy(addr.sun_path, socketPath.c_str(), sizeof(addr.sun_path) - 1);

            if (connect(fd, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr)) != 0) {
                close(fd);
                usleep(250000);
                continue;
            }

            // RFB 3.8 Handshake
            uint8_t version[12] = {};
            if (!readExact(fd, version, 12)) { close(fd); usleep(250000); continue; }
            const char* clientVer = "RFB 003.008\n";
            if (!writeExact(fd, reinterpret_cast<const uint8_t*>(clientVer), 12)) { close(fd); continue; }

            uint8_t numSecTypes = 0;
            if (!readExact(fd, &numSecTypes, 1) || numSecTypes == 0) { close(fd); continue; }
            std::vector<uint8_t> secTypes(numSecTypes);
            if (!readExact(fd, secTypes.data(), numSecTypes)) { close(fd); continue; }
            uint8_t chosenSec = 1; // None (local Unix socket)
            if (!writeExact(fd, &chosenSec, 1)) { close(fd); continue; }

            uint8_t secResult[4] = {};
            if (!readExact(fd, secResult, 4) || readU32BE(secResult) != 0) {
                close(fd);
                usleep(250000);
                continue;
            }

            // ClientInit (shared = 1)
            uint8_t shared = 1;
            if (!writeExact(fd, &shared, 1)) { close(fd); continue; }

            // ServerInit
            uint8_t srvInit[24] = {};
            if (!readExact(fd, srvInit, 24)) { close(fd); continue; }
            uint16_t w = readU16BE(srvInit);
            uint16_t h = readU16BE(srvInit + 2);
            uint32_t nameLen = readU32BE(srvInit + 20);
            if (nameLen > 0 && nameLen < 4096) {
                std::vector<uint8_t> skip(nameLen);
                if (!readExact(fd, skip.data(), nameLen)) { close(fd); continue; }
            }

            // Request 32-bit little-endian RGBA8888 (exact GL_RGBA layout)
            uint8_t pfMsg[20] = {};
            pfMsg[0] = kMsgSetPixelFormat;
            pfMsg[4] = 32;  // bpp
            pfMsg[5] = 24;  // depth
            pfMsg[6] = 0;   // little-endian
            pfMsg[7] = 1;   // true-color
            putU16BE(pfMsg + 8, 255);  // red-max
            putU16BE(pfMsg + 10, 255); // green-max
            putU16BE(pfMsg + 12, 255); // blue-max
            pfMsg[14] = 0;  // red-shift
            pfMsg[15] = 8;  // green-shift
            pfMsg[16] = 16; // blue-shift
            if (!writeExact(fd, pfMsg, sizeof(pfMsg))) { close(fd); continue; }

            // SetEncodings: Raw, CopyRect, DesktopSize
            uint8_t encMsg[16] = {};
            encMsg[0] = kMsgSetEncodings;
            putU16BE(encMsg + 2, 3);
            putU32BE(encMsg + 4, static_cast<uint32_t>(kEncCopyRect));
            putU32BE(encMsg + 8, static_cast<uint32_t>(kEncRaw));
            putU32BE(encMsg + 12, static_cast<uint32_t>(kEncDesktopSize));
            if (!writeExact(fd, encMsg, sizeof(encMsg))) { close(fd); continue; }

            {
                std::lock_guard<std::mutex> lock(fbMutex);
                fbWidth = w;
                fbHeight = h;
                framebuffer.assign(static_cast<size_t>(w) * h * 4, 0);
                fbResized = true;
                markDirty(0, 0, w, h);
            }

            rfbFd.store(fd);
            LOGI("RFB 3.8 connected: %ux%u", w, h);

            if (!sendFbUpdateRequest(fd, false, w, h)) {
                rfbFd.store(-1);
                close(fd);
                continue;
            }

            std::vector<uint8_t> scratch;
            while (running.load()) {
                uint8_t msgType = 0;
                if (!readExact(fd, &msgType, 1)) break;

                if (msgType == 0) { // FramebufferUpdate
                    uint8_t hdr[3] = {};
                    if (!readExact(fd, hdr, 3)) break;
                    const uint16_t numRects = readU16BE(hdr + 1);
                    bool resizedThisUpdate = false;
                    bool updateOk = true;

                    for (uint16_t r = 0; r < numRects; ++r) {
                        uint8_t rh[12] = {};
                        if (!readExact(fd, rh, 12)) { updateOk = false; break; }
                        const int rx = readU16BE(rh);
                        const int ry = readU16BE(rh + 2);
                        const int rw = readU16BE(rh + 4);
                        const int rhgt = readU16BE(rh + 6);
                        const int32_t enc = readS32BE(rh + 8);

                        if (enc == kEncDesktopSize) {
                            std::lock_guard<std::mutex> lock(fbMutex);
                            w = static_cast<uint16_t>(rw);
                            h = static_cast<uint16_t>(rhgt);
                            fbWidth = w;
                            fbHeight = h;
                            framebuffer.assign(static_cast<size_t>(w) * h * 4, 0);
                            fbResized = true;
                            markDirty(0, 0, w, h);
                            resizedThisUpdate = true;
                        } else if (enc == kEncRaw) {
                            const size_t bytes = static_cast<size_t>(rw) * rhgt * 4;
                            scratch.resize(bytes);
                            if (!readExact(fd, scratch.data(), bytes)) { updateOk = false; break; }

                            std::lock_guard<std::mutex> lock(fbMutex);
                            if (fbWidth > 0 && fbHeight > 0 && rx + rw <= fbWidth && ry + rhgt <= fbHeight) {
                                const size_t rowBytes = static_cast<size_t>(rw) * 4;
                                for (int row = 0; row < rhgt; ++row) {
                                    uint8_t* dst = framebuffer.data() +
                                        (static_cast<size_t>(ry + row) * fbWidth + rx) * 4;
                                    const uint8_t* src = scratch.data() + static_cast<size_t>(row) * rowBytes;
                                    std::memcpy(dst, src, rowBytes);
                                }
                                markDirty(rx, ry, rw, rhgt);
                            }
                        } else if (enc == kEncCopyRect) {
                            uint8_t srcPos[4] = {};
                            if (!readExact(fd, srcPos, 4)) { updateOk = false; break; }
                            const int sx = readU16BE(srcPos);
                            const int sy = readU16BE(srcPos + 2);
                            std::lock_guard<std::mutex> lock(fbMutex);
                            if (sx + rw <= fbWidth && sy + rhgt <= fbHeight &&
                                rx + rw <= fbWidth && ry + rhgt <= fbHeight) {
                                const size_t rowBytes = static_cast<size_t>(rw) * 4;
                                scratch.resize(static_cast<size_t>(rhgt) * rowBytes);
                                for (int row = 0; row < rhgt; ++row) {
                                    const uint8_t* src = framebuffer.data() +
                                        (static_cast<size_t>(sy + row) * fbWidth + sx) * 4;
                                    std::memcpy(scratch.data() + row * rowBytes, src, rowBytes);
                                }
                                for (int row = 0; row < rhgt; ++row) {
                                    uint8_t* dst = framebuffer.data() +
                                        (static_cast<size_t>(ry + row) * fbWidth + rx) * 4;
                                    std::memcpy(dst, scratch.data() + row * rowBytes, rowBytes);
                                }
                                markDirty(rx, ry, rw, rhgt);
                            }
                        } else {
                            LOGW("Unsupported RFB encoding %d; reconnecting", enc);
                            updateOk = false;
                            break;
                        }
                    }

                    if (!updateOk) break;
                    recordGuestCommit();

                    if (!sendFbUpdateRequest(fd, !resizedThisUpdate, w, h)) break;
                } else if (msgType == 1) { // SetColourMapEntries (skip)
                    uint8_t h5[5] = {};
                    if (!readExact(fd, h5, 5)) break;
                    const uint16_t cnt = readU16BE(h5 + 3);
                    scratch.resize(static_cast<size_t>(cnt) * 6);
                    if (!readExact(fd, scratch.data(), scratch.size())) break;
                } else if (msgType == 2) { // Bell
                    // ignored
                } else if (msgType == 3) { // ServerCutText (skip)
                    uint8_t h7[7] = {};
                    if (!readExact(fd, h7, 7)) break;
                    const uint32_t len = readU32BE(h7 + 3);
                    if (len > 0 && len < 1048576) {
                        scratch.resize(len);
                        if (!readExact(fd, scratch.data(), len)) break;
                    }
                } else {
                    break;
                }
            }

            rfbFd.store(-1);
            close(fd);
            if (running.load()) usleep(250000);
        }
    }

    void renderSoftwareFallback(ANativeWindow* win) {
        std::lock_guard<std::mutex> fbLock(fbMutex);
        if (fbWidth <= 0 || fbHeight <= 0 || framebuffer.empty()) return;

        ANativeWindow_setBuffersGeometry(win, fbWidth, fbHeight, WINDOW_FORMAT_RGBA_8888);
        ANativeWindow_Buffer buf{};
        if (ANativeWindow_lock(win, &buf, nullptr) != 0) return;

        auto* dstBase = static_cast<uint8_t*>(buf.bits);
        const int copyW = std::min(fbWidth, buf.width);
        const int copyH = std::min(fbHeight, buf.height);
        const size_t rowBytes = static_cast<size_t>(copyW) * 4;
        for (int y = 0; y < copyH; ++y) {
            std::memcpy(
                dstBase + static_cast<size_t>(y) * buf.stride * 4,
                framebuffer.data() + static_cast<size_t>(y) * fbWidth * 4,
                rowBytes
            );
        }
        ANativeWindow_unlockAndPost(win);
        hasDirty = false;
        fbResized = false;
    }

    void renderFrame() {
        std::lock_guard<std::mutex> sLock(surfaceMutex);
        if (!window || surfaceW <= 0 || surfaceH <= 0) return;

        if (surfaceChanged) {
            surfaceChanged = false;
            if (initEglForWindow(window)) {
                renderMode.store(static_cast<int>(RenderMode::Gles3));
                std::lock_guard<std::mutex> infoLock(infoMutex);
                fallbackReason.clear();
            } else {
                teardownEgl();
                renderMode.store(static_cast<int>(RenderMode::SoftwareBlit));
                std::lock_guard<std::mutex> infoLock(infoMutex);
                fallbackReason = "EGL/GLES3 init failed; running safe software blit fallback.";
                LOGW("%s", fallbackReason.c_str());
            }
        }

        const auto mode = static_cast<RenderMode>(renderMode.load());
        if (mode == RenderMode::SoftwareBlit) {
            renderSoftwareFallback(window);
            recordHostFramePresented();
            return;
        }
        if (mode != RenderMode::Gles3 || eglDisplay == EGL_NO_DISPLAY) return;

        // Upload only dirty guest framebuffer rectangle to GPU texture
        int fw = 0, fh = 0;
        {
            std::lock_guard<std::mutex> fbLock(fbMutex);
            fw = fbWidth;
            fh = fbHeight;
            if (fw > 0 && fh > 0 && !framebuffer.empty()) {
                glBindTexture(GL_TEXTURE_2D, texture);
                glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
                if (fbResized || texW != fw || texH != fh) {
                    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, fw, fh, 0, GL_RGBA, GL_UNSIGNED_BYTE, framebuffer.data());
                    texW = fw;
                    texH = fh;
                    fbResized = false;
                    hasDirty = false;
                } else if (hasDirty) {
                    const int x0 = std::clamp(dirtyX0, 0, fw);
                    const int y0 = std::clamp(dirtyY0, 0, fh);
                    const int rw = std::clamp(dirtyX1, x0, fw) - x0;
                    const int rh = std::clamp(dirtyY1, y0, fh) - y0;
                    if (rw > 0 && rh > 0) {
                        glPixelStorei(GL_UNPACK_ROW_LENGTH, fw);
                        glTexSubImage2D(
                            GL_TEXTURE_2D, 0, x0, y0, rw, rh, GL_RGBA, GL_UNSIGNED_BYTE,
                            framebuffer.data() + (static_cast<size_t>(y0) * fw + x0) * 4
                        );
                        glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
                    }
                    hasDirty = false;
                }
            }
        }

        glViewport(0, 0, surfaceW, surfaceH);
        glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
        glClear(GL_COLOR_BUFFER_BIT);

        if (texW > 0 && texH > 0) {
            const float viewAspect = static_cast<float>(surfaceW) / static_cast<float>(surfaceH);
            const int aw = targetAspectW.load();
            const int ah = targetAspectH.load();
            const float guestAspect = (aw > 0 && ah > 0)
                ? static_cast<float>(aw) / static_cast<float>(ah)
                : static_cast<float>(texW) / static_cast<float>(texH);

            float sx = 1.0f, sy = 1.0f;
            if (guestAspect > viewAspect) {
                sy = viewAspect / guestAspect;
            } else {
                sx = guestAspect / viewAspect;
            }
            const float z = std::clamp(zoom.load(), 1.0f, 4.0f);
            sx *= z;
            sy *= z;

            static const GLfloat verts[] = {
                -1.f, -1.f,  0.f, 1.f,
                 1.f, -1.f,  1.f, 1.f,
                -1.f,  1.f,  0.f, 0.f,
                 1.f,  1.f,  1.f, 0.f
            };
            glUseProgram(program);
            glUniform2f(uScaleLoc, sx, sy);
            glUniform2f(uOffsetLoc, panX.load(), panY.load());
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, texture);

            glBindBuffer(GL_ARRAY_BUFFER, 0);
            glEnableVertexAttribArray(0);
            glEnableVertexAttribArray(1);
            glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(GLfloat), verts);
            glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(GLfloat), verts + 2);
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        }

        eglSwapBuffers(eglDisplay, eglSurface);
        recordHostFramePresented();
    }
};

DisplayState gDisplay;

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeDisplayStart(
    JNIEnv* env, jclass, jstring jSocketPath
) {
    const char* raw = env->GetStringUTFChars(jSocketPath, nullptr);
    std::string path = raw ? raw : "";
    if (raw) env->ReleaseStringUTFChars(jSocketPath, raw);

    if (gDisplay.running.exchange(false) && gDisplay.rfbThread.joinable()) {
        const int fd = gDisplay.rfbFd.exchange(-1);
        if (fd >= 0) shutdown(fd, SHUT_RDWR);
        gDisplay.rfbThread.join();
    }
    if (path.empty()) return;

    gDisplay.resetGuestCounters();
    gDisplay.running.store(true);
    gDisplay.rfbThread = std::thread([path]() { gDisplay.rfbLoop(path); });
}

JNIEXPORT void JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeDisplayStop(JNIEnv*, jclass) {
    gDisplay.running.store(false);
    const int fd = gDisplay.rfbFd.exchange(-1);
    if (fd >= 0) {
        shutdown(fd, SHUT_RDWR);
        close(fd);
    }
    if (gDisplay.rfbThread.joinable()) {
        gDisplay.rfbThread.join();
    }
    std::lock_guard<std::mutex> lock(gDisplay.surfaceMutex);
    gDisplay.teardownEgl();
    gDisplay.resetGuestCounters();
    gDisplay.renderMode.store(static_cast<int>(RenderMode::Disconnected));
}

JNIEXPORT void JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeDisplayAttachSurface(
    JNIEnv* env, jclass, jobject jSurface, jint width, jint height
) {
    std::lock_guard<std::mutex> lock(gDisplay.surfaceMutex);
    gDisplay.teardownEgl();
    if (gDisplay.window != nullptr) {
        ANativeWindow_release(gDisplay.window);
        gDisplay.window = nullptr;
    }
    if (jSurface != nullptr && width > 0 && height > 0) {
        ANativeWindow* win = ANativeWindow_fromSurface(env, jSurface);
        if (win != nullptr) {
            gDisplay.window = win;
            gDisplay.surfaceW = width;
            gDisplay.surfaceH = height;
            gDisplay.surfaceChanged = true;
            return;
        }
    }
    gDisplay.surfaceW = 0;
    gDisplay.surfaceH = 0;
    gDisplay.surfaceChanged = false;
    gDisplay.renderMode.store(static_cast<int>(RenderMode::Disconnected));
}

JNIEXPORT void JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeDisplayRenderFrame(JNIEnv*, jclass) {
    gDisplay.renderFrame();
}

JNIEXPORT void JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeDisplaySetTransform(
    JNIEnv*, jclass, jfloat zoom, jfloat panX, jfloat panY, jint aspectW, jint aspectH
) {
    gDisplay.zoom.store(std::clamp(zoom, 1.0f, 4.0f));
    gDisplay.panX.store(std::clamp(panX, -2.0f, 2.0f));
    gDisplay.panY.store(std::clamp(panY, -2.0f, 2.0f));
    gDisplay.targetAspectW.store(std::max(0, aspectW));
    gDisplay.targetAspectH.store(std::max(0, aspectH));
}

JNIEXPORT jfloatArray JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeDisplayGetStats(JNIEnv* env, jclass) {
    int gw = 0, gh = 0;
    {
        std::lock_guard<std::mutex> lock(gDisplay.fbMutex);
        gw = gDisplay.fbWidth;
        gh = gDisplay.fbHeight;
    }
    float hostFps = 0.0f, guestFps = 0.0f, frameMs = 0.0f, jitterMs = 0.0f;
    {
        std::lock_guard<std::mutex> lock(gDisplay.statsMutex);
        hostFps = DisplayState::sanitizeFinite(gDisplay.measuredHostFps);
        guestFps = DisplayState::sanitizeFinite(gDisplay.measuredGuestFps);
        frameMs = DisplayState::sanitizeFinite(gDisplay.measuredFrameMs);
        jitterMs = DisplayState::sanitizeFinite(gDisplay.measuredJitterMs);
    }
    jfloat out[7] = {
        hostFps,
        guestFps,
        static_cast<jfloat>(gw),
        static_cast<jfloat>(gh),
        static_cast<jfloat>(gDisplay.renderMode.load(std::memory_order_relaxed)),
        frameMs,
        jitterMs
    };
    jfloatArray arr = env->NewFloatArray(7);
    if (arr != nullptr) {
        env->SetFloatArrayRegion(arr, 0, 7, out);
    }
    return arr;
}

JNIEXPORT jstring JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeDisplayGetFallbackReason(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lock(gDisplay.infoMutex);
    return env->NewStringUTF(gDisplay.fallbackReason.c_str());
}

JNIEXPORT void JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeSendPointerEvent(
    JNIEnv*, jclass, jint x, jint y, jint buttonMask
) {
    const int fd = gDisplay.rfbFd.load();
    if (fd < 0) return;

    int fw = 0, fh = 0;
    {
        std::lock_guard<std::mutex> lock(gDisplay.fbMutex);
        fw = gDisplay.fbWidth;
        fh = gDisplay.fbHeight;
    }
    if (fw <= 0 || fh <= 0) return;

    const uint16_t cx = static_cast<uint16_t>(std::clamp(x, 0, fw - 1));
    const uint16_t cy = static_cast<uint16_t>(std::clamp(y, 0, fh - 1));
    uint8_t msg[6] = {};
    msg[0] = kMsgPointerEvent;
    msg[1] = static_cast<uint8_t>(buttonMask & 0xFF);
    putU16BE(msg + 2, cx);
    putU16BE(msg + 4, cy);

    std::lock_guard<std::mutex> lock(gDisplay.socketWriteMutex);
    writeExact(fd, msg, sizeof(msg));
}

JNIEXPORT void JNICALL
Java_com_aethervm_app_core_engine_NativeBridge_nativeSendKeyEvent(
    JNIEnv*, jclass, jint keysym, jboolean down
) {
    const int fd = gDisplay.rfbFd.load();
    if (fd < 0) return;
    uint8_t msg[8] = {};
    msg[0] = kMsgKeyEvent;
    msg[1] = down ? 1 : 0;
    putU32BE(msg + 4, static_cast<uint32_t>(keysym));

    std::lock_guard<std::mutex> lock(gDisplay.socketWriteMutex);
    writeExact(fd, msg, sizeof(msg));
}

} // extern "C"
