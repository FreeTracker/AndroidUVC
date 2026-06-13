#include <jni.h>
#include <string>
#include <android/log.h>
#include <string.h>
#include <malloc.h>
#include <sstream>
#include <atomic>
#include <thread>
#include <map>
#include <mutex>
#include <memory>
#include <chrono>
#include <set>
#include <tuple>
#include <vector>

extern "C" {
    #include <libusb.h>
    #include <libuvc/libuvc.h>
    #include "libuvc/libuvc_internal.h"
    uvc_error_t uvc_open_internal(uvc_device_t *dev, libusb_device_handle *usb_devh, uvc_device_handle_t **devh);
}

#define TAG "UVC_NATIVE"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

// Global Libusb Context and Event Thread
static libusb_context *g_usb_ctx = nullptr;
static std::thread g_event_thread;
static std::atomic<bool> g_event_thread_run{false};
static std::mutex g_usb_init_mutex;
static std::mutex g_callback_mutex;

void global_usb_event_thread() {
    LOGI("Global USB event thread started");
    while (g_event_thread_run) {
        struct timeval tv = {0, 100000};
        libusb_handle_events_timeout_completed(g_usb_ctx, &tv, NULL);
    }
    LOGI("Global USB event thread stopped");
}

void ensure_usb_ctx() {
    std::lock_guard<std::mutex> lock(g_usb_init_mutex);
    if (!g_usb_ctx) {
        // Option 2 is LIBUSB_OPTION_NO_DEVICE_DISCOVERY in many libusb-1.0.22+ versions
        // On some platforms it might be different, but for Android UVC it's standard.
        libusb_set_option(NULL, (libusb_option)2);
        if (libusb_init(&g_usb_ctx) >= 0) {
            g_event_thread_run = true;
            g_event_thread = std::thread(global_usb_event_thread);
        } else {
            LOGE("Failed to initialize libusb context");
            g_usb_ctx = nullptr;
        }
    }
}

void clear_java_callback(JNIEnv *env);

void shutdown_usb_ctx_if_idle() {
    {
        std::lock_guard<std::mutex> lock(g_usb_init_mutex);
        if (!g_usb_ctx) {
            return;
        }
    }

    g_event_thread_run = false;
    if (g_event_thread.joinable()) {
        g_event_thread.join();
    }

    std::lock_guard<std::mutex> lock(g_usb_init_mutex);
    if (g_usb_ctx) {
        libusb_exit(g_usb_ctx);
        g_usb_ctx = nullptr;
    }
}

void release_claimed_stream_interfaces(uvc_device_handle_t *devh, int fd) {
    if (!devh || !devh->info) {
        return;
    }

    const auto control_if = devh->info->ctrl_if.bInterfaceNumber;
    for (int if_idx = 0; if_idx < 32; ++if_idx) {
        const auto mask = (1u << if_idx);
        if (!(devh->claimed & mask) || if_idx == control_if) {
            continue;
        }

        LOGI("Native[%d]: Releasing leftover claimed stream interface %d", fd, if_idx);
        uvc_release_if(devh, if_idx);
    }
}

struct CameraContext {
    int fd;
    uvc_context_t *uvc_ctx = nullptr;
    uvc_device_handle_t *devh = nullptr;
    uvc_device_t *dev = nullptr;
    
    jobject java_buffer = nullptr;
    uint8_t *buffer_ptr = nullptr;
    jlong buffer_capacity = 0;
    std::atomic<uint64_t> frame_count{0};
    std::recursive_mutex buffer_mutex;
    std::mutex uvc_mutex; // Protects libuvc streaming operations
    std::string active_format = "MJPG";

    std::atomic<bool> cleaned_up{false};

    void cleanup(JNIEnv* env) {
        bool expected = false;
        if (!cleaned_up.compare_exchange_strong(expected, true)) {
            return;
        }

        {
            std::lock_guard<std::mutex> lock(uvc_mutex);
            if (devh) {
                uvc_stop_streaming(devh);
                release_claimed_stream_interfaces(devh, fd);
                uvc_close(devh);
                devh = nullptr;
            }

            if (dev) {
                uvc_unref_device(dev);
                dev = nullptr;
            }
            if (uvc_ctx) {
                uvc_exit(uvc_ctx);
                uvc_ctx = nullptr;
            }
        }

        {
            std::lock_guard<std::recursive_mutex> lock(buffer_mutex);
            if (java_buffer && env) {
                env->DeleteGlobalRef(java_buffer);
                java_buffer = nullptr;
            }
            buffer_ptr = nullptr;
            buffer_capacity = 0;
        }
    }

    ~CameraContext() {
        cleanup(nullptr);
    }
};

static JavaVM *g_jvm = nullptr;
static jobject g_java_callback_obj = nullptr;
static jmethodID g_on_frame_mid = nullptr;

static std::map<int, std::shared_ptr<CameraContext>> g_camera_map;
static std::mutex g_map_mutex;

std::shared_ptr<CameraContext> get_camera_context(int fd) {
    std::lock_guard<std::mutex> lock(g_map_mutex);
    auto it = g_camera_map.find(fd);
    if (it != g_camera_map.end()) {
        return it->second;
    }
    return nullptr;
}

static const char *format_name_for_frame(uvc_frame_format format) {
    switch (format) {
        case UVC_FRAME_FORMAT_H264: return "H264";
        case UVC_FRAME_FORMAT_YUYV: return "YUYV";
        case UVC_FRAME_FORMAT_NV12: return "NV12";
        case UVC_FRAME_FORMAT_MJPEG: return "MJPG";
        default: return "UNKNOWN";
    }
}

static bool is_supported_fourcc(const char *fourcc, uint8_t subtype) {
    return strcmp(fourcc, "H264") == 0 ||
           strcmp(fourcc, "H265") == 0 ||
           strcmp(fourcc, "HEVC") == 0 ||
           strcmp(fourcc, "YUY2") == 0 ||
           strcmp(fourcc, "YUYV") == 0 ||
           strcmp(fourcc, "NV12") == 0 ||
           strcmp(fourcc, "MJPG") == 0 ||
           strcmp(fourcc, "JPEG") == 0 ||
           subtype == UVC_VS_FORMAT_MJPEG;
}

static const char *display_format_name(const char *fourcc, uint8_t subtype) {
    if (strcmp(fourcc, "H265") == 0 || strcmp(fourcc, "HEVC") == 0) return "HEVC";
    if (strcmp(fourcc, "H264") == 0) return "H264";
    if (strcmp(fourcc, "NV12") == 0) return "NV12";
    if (strcmp(fourcc, "YUY2") == 0 || strcmp(fourcc, "YUYV") == 0) return "YUYV";
    if (strcmp(fourcc, "MJPG") == 0 || strcmp(fourcc, "JPEG") == 0 || subtype == UVC_VS_FORMAT_MJPEG) return "MJPG";
    return "UNKNOWN";
}

static uvc_frame_format libuvc_format_for_name(const char *name) {
    if (strcmp(name, "H264") == 0) return UVC_FRAME_FORMAT_H264;
    if (strcmp(name, "NV12") == 0) return UVC_FRAME_FORMAT_NV12;
    if (strcmp(name, "YUYV") == 0) return UVC_FRAME_FORMAT_YUYV;
    if (strcmp(name, "MJPG") == 0) return UVC_FRAME_FORMAT_MJPEG;
    return UVC_FRAME_FORMAT_UNKNOWN;
}

uvc_error_t negotiate_stream_ctrl(
        uvc_device_handle_t *devh,
        uvc_stream_ctrl_t *ctrl,
        int fd,
        int width,
        int height,
        int fps,
        const char *requested_format) {
    if (!devh || !ctrl) {
        return UVC_ERROR_INVALID_PARAM;
    }

    std::vector<std::tuple<uint8_t, uint8_t, uint8_t, uint32_t>> candidates;
    const uvc_format_desc_t *format_desc = uvc_get_format_descs(devh);
    while (format_desc) {
        char fourcc[5] = {0};
        memcpy(fourcc, format_desc->fourccFormat, 4);
        const char *format_name = display_format_name(fourcc, format_desc->bDescriptorSubtype);
        if (strcmp(format_name, requested_format) == 0) {
            const uvc_frame_desc_t *frame_desc = format_desc->frame_descs;
            while (frame_desc) {
                if (frame_desc->wWidth == width && frame_desc->wHeight == height) {
                    if (frame_desc->intervals) {
                        for (uint32_t *interval = frame_desc->intervals; *interval; ++interval) {
                            const auto current_fps = static_cast<int>(10000000 / *interval);
                            if (fps == 0 || current_fps == fps) {
                                candidates.emplace_back(
                                        format_desc->bFormatIndex,
                                        frame_desc->bFrameIndex,
                                        format_desc->parent->bInterfaceNumber,
                                        *interval);
                            }
                        }
                    } else if (frame_desc->dwMinFrameInterval > 0 && frame_desc->dwMaxFrameInterval > 0) {
                        uint32_t step = frame_desc->dwFrameIntervalStep > 0 ? frame_desc->dwFrameIntervalStep : frame_desc->dwMinFrameInterval;
                        for (uint32_t interval = frame_desc->dwMinFrameInterval; interval <= frame_desc->dwMaxFrameInterval; interval += step) {
                            const auto current_fps = static_cast<int>(10000000 / interval);
                            if (fps == 0 || current_fps == fps) {
                                candidates.emplace_back(
                                        format_desc->bFormatIndex,
                                        frame_desc->bFrameIndex,
                                        format_desc->parent->bInterfaceNumber,
                                        interval);
                            }
                        }
                    } else if (frame_desc->dwDefaultFrameInterval > 0) {
                        const auto current_fps = static_cast<int>(10000000 / frame_desc->dwDefaultFrameInterval);
                        if (fps == 0 || current_fps == fps) {
                            candidates.emplace_back(
                                    format_desc->bFormatIndex,
                                    frame_desc->bFrameIndex,
                                    format_desc->parent->bInterfaceNumber,
                                    frame_desc->dwDefaultFrameInterval);
                        }
                    }
                }
                frame_desc = frame_desc->next;
            }
        }
        format_desc = format_desc->next;
    }

    if (candidates.empty()) {
        return UVC_ERROR_INVALID_MODE;
    }

    uvc_error_t last_error = UVC_ERROR_INVALID_MODE;
    for (const auto &candidate : candidates) {
        memset(ctrl, 0, sizeof(*ctrl));
        ctrl->bFormatIndex = std::get<0>(candidate);
        ctrl->bFrameIndex = std::get<1>(candidate);
        ctrl->bInterfaceNumber = std::get<2>(candidate);
        ctrl->dwFrameInterval = std::get<3>(candidate);
        ctrl->bmHint = (1 << 0);

        uvc_claim_if(devh, ctrl->bInterfaceNumber);
        uvc_query_stream_ctrl(devh, ctrl, 1, UVC_GET_MAX);

        ctrl->bFormatIndex = std::get<0>(candidate);
        ctrl->bFrameIndex = std::get<1>(candidate);
        ctrl->bInterfaceNumber = std::get<2>(candidate);
        ctrl->dwFrameInterval = std::get<3>(candidate);
        ctrl->bmHint = (1 << 0);

        LOGI("Native[%d]: Probing %s candidate fmt=%u frame=%u if=%u interval=%u (~%d fps)",
             fd,
             requested_format,
             static_cast<unsigned>(ctrl->bFormatIndex),
             static_cast<unsigned>(ctrl->bFrameIndex),
             static_cast<unsigned>(ctrl->bInterfaceNumber),
             static_cast<unsigned>(ctrl->dwFrameInterval),
             ctrl->dwFrameInterval ? static_cast<int>(10000000 / ctrl->dwFrameInterval) : 0);

        const auto res = uvc_probe_stream_ctrl(devh, ctrl);
        if (res == UVC_SUCCESS) {
            return UVC_SUCCESS;
        }

        LOGE("Native[%d]: Candidate fmt=%u frame=%u probe failed: %s",
             fd,
             static_cast<unsigned>(ctrl->bFormatIndex),
             static_cast<unsigned>(ctrl->bFrameIndex),
             uvc_strerror(res));
        uvc_release_if(devh, ctrl->bInterfaceNumber);
        last_error = res;
    }

    return last_error;
}

void refresh_java_callback(JNIEnv *env, jobject thiz) {
    std::lock_guard<std::mutex> lock(g_callback_mutex);
    if (g_java_callback_obj) {
        env->DeleteGlobalRef(g_java_callback_obj);
        g_java_callback_obj = nullptr;
    }
    env->GetJavaVM(&g_jvm);
    g_java_callback_obj = env->NewGlobalRef(thiz);
    jclass service_class = env->GetObjectClass(thiz);
    g_on_frame_mid = env->GetMethodID(service_class, "onFrameReady", "(IILjava/lang/String;II)V");
    env->DeleteLocalRef(service_class);
}

void clear_java_callback(JNIEnv *env) {
    std::lock_guard<std::mutex> lock(g_callback_mutex);
    if (g_java_callback_obj && env) {
        env->DeleteGlobalRef(g_java_callback_obj);
    }
    g_java_callback_obj = nullptr;
    g_on_frame_mid = nullptr;
}

void frame_callback(uvc_frame_t *frame, void *ptr) {
    CameraContext *ctx = (CameraContext*)ptr;
    ctx->frame_count++;

    if (!ctx->buffer_ptr) return;
    if (frame->data_bytes == 0) return;

    {
        std::lock_guard<std::recursive_mutex> lock(ctx->buffer_mutex);
        if (ctx->cleaned_up || !ctx->buffer_ptr) return;
        if (static_cast<jlong>(frame->data_bytes) > ctx->buffer_capacity) {
            LOGE("Native[%d]: Dropping oversized frame (%zu > %lld)",
                 ctx->fd, frame->data_bytes, static_cast<long long>(ctx->buffer_capacity));
            return;
        }
        memcpy(ctx->buffer_ptr, frame->data, frame->data_bytes);
    }

    JNIEnv *env = nullptr;
    bool did_attach = false;
    if (g_jvm->GetEnv((void**)&env, JNI_VERSION_1_6) == JNI_EDETACHED) {
        if (g_jvm->AttachCurrentThread(&env, NULL) != JNI_OK) return;
        did_attach = true;
    }

    {
        std::lock_guard<std::mutex> lock(g_callback_mutex);
        if (g_java_callback_obj && g_on_frame_mid) {
            const char *callback_format = ctx->active_format.empty()
                                          ? format_name_for_frame(frame->frame_format)
                                          : ctx->active_format.c_str();
            jstring format = env->NewStringUTF(callback_format);
            env->CallVoidMethod(
                    g_java_callback_obj,
                    g_on_frame_mid,
                    (jint)ctx->fd,
                    (jint)frame->data_bytes,
                    format,
                    (jint)frame->width,
                    (jint)frame->height);
            env->DeleteLocalRef(format);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
        } else {
            LOGE("Native[%d]: Frame arrived but Java callback is not attached", ctx->fd);
        }
    }

    if (did_attach) {
        g_jvm->DetachCurrentThread();
    }
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
    g_jvm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_net_d7z_net_oss_uvc_UvcStreamingService_lockBuffer(JNIEnv *env, jobject thiz, jint fd) {
    auto ctx = get_camera_context(fd);
    if (!ctx) return JNI_FALSE;
    ctx->buffer_mutex.lock();
    if (ctx->cleaned_up) {
        ctx->buffer_mutex.unlock();
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_net_d7z_net_oss_uvc_UvcStreamingService_unlockBuffer(JNIEnv *env, jobject thiz, jint fd) {
    auto ctx = get_camera_context(fd);
    if (ctx) {
        ctx->buffer_mutex.unlock();
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_net_d7z_net_oss_uvc_UvcStreamingService_getDeviceSupportedFormats(JNIEnv *env, jobject thiz, jint fd) {
    ensure_usb_ctx();
    if (!g_usb_ctx) {
        LOGE("libusb_context not available");
        return env->NewStringUTF("");
    }

    std::shared_ptr<CameraContext> old_ctx;
    {
        std::lock_guard<std::mutex> lock(g_map_mutex);
        auto it = g_camera_map.find(fd);
        if (it != g_camera_map.end()) {
            old_ctx = it->second;
            g_camera_map.erase(it);
        }
    }
    
    if (old_ctx) {
        old_ctx->cleanup(env);
    }

    auto ctx = std::make_shared<CameraContext>();
    ctx->fd = fd;

    libusb_device_handle *usb_handle = NULL;
    if (libusb_wrap_sys_device(g_usb_ctx, (intptr_t)fd, &usb_handle) < 0) {
        LOGE("libusb_wrap_sys_device failed for FD %d", fd);
        ctx->cleanup(env); return env->NewStringUTF("");
    }

    if (uvc_init(&ctx->uvc_ctx, g_usb_ctx) < 0) {
        LOGE("uvc_init failed for FD %d", fd);
        libusb_close(usb_handle); ctx->cleanup(env); return env->NewStringUTF("");
    }

    ctx->dev = (uvc_device_t *)calloc(1, sizeof(uvc_device_t));
    ctx->dev->ctx = ctx->uvc_ctx;
    ctx->dev->usb_dev = libusb_get_device(usb_handle);
    libusb_ref_device(ctx->dev->usb_dev);
    ctx->dev->ref = 1;

    libusb_device_descriptor desc{};
    if (libusb_get_device_descriptor(ctx->dev->usb_dev, &desc) == 0) {
        LOGI("Native[%d]: USB device descriptor vid=0x%04x pid=0x%04x class=%u subclass=%u proto=%u",
             fd, desc.idVendor, desc.idProduct, desc.bDeviceClass, desc.bDeviceSubClass, desc.bDeviceProtocol);
    } else {
        LOGE("Native[%d]: Failed to read USB device descriptor", fd);
    }

    uvc_error_t open_res = uvc_open_internal(ctx->dev, usb_handle, &ctx->devh);
    if (open_res != UVC_SUCCESS) {
        LOGE("uvc_open_internal failed for FD %d: %s (%d)", fd, uvc_strerror(open_res), open_res);
        ctx->cleanup(env); return env->NewStringUTF("");
    }

    {
        std::lock_guard<std::mutex> lock(g_map_mutex);
        g_camera_map[fd] = ctx;
    }

    std::stringstream ss;
    std::set<std::string> seen_modes;
    const uvc_format_desc_t *format_desc = uvc_get_format_descs(ctx->devh);
    while (format_desc) {
        char fourcc[5] = {0};
        memcpy(fourcc, format_desc->fourccFormat, 4);
        LOGI("Native[%d]: format index=%u fourcc=%s bpp=%u subtype=%u",
             fd, format_desc->bFormatIndex, fourcc, format_desc->bBitsPerPixel, format_desc->bDescriptorSubtype);
        if (is_supported_fourcc(fourcc, format_desc->bDescriptorSubtype)) {
            const char *format_name = display_format_name(fourcc, format_desc->bDescriptorSubtype);
            const uvc_frame_desc_t *frame_desc = format_desc->frame_descs;
            while (frame_desc) {
                std::stringstream frame_log;
                frame_log << "Native[" << fd << "]: " << format_name << " frame "
                          << frame_desc->wWidth << "x" << frame_desc->wHeight << " fps=";
                std::stringstream mode_ss;
                mode_ss << format_name << "|" << frame_desc->wWidth << "x" << frame_desc->wHeight << ":";
                bool has_fps = false;
                if (frame_desc->intervals) {
                    for (uint32_t *interval = frame_desc->intervals; *interval; ++interval) {
                        const auto current_fps = (10000000 / *interval);
                        mode_ss << current_fps << ( (*(interval+1)) ? "," : "" );
                        frame_log << current_fps << ( (*(interval+1)) ? "," : "" );
                        has_fps = true;
                    }
                } else if (frame_desc->dwMinFrameInterval > 0 && frame_desc->dwMaxFrameInterval > 0) {
                    uint32_t step = frame_desc->dwFrameIntervalStep > 0 ? frame_desc->dwFrameIntervalStep : frame_desc->dwMinFrameInterval;
                    for (uint32_t interval = frame_desc->dwMinFrameInterval; interval <= frame_desc->dwMaxFrameInterval; interval += step) {
                        const auto current_fps = (10000000 / interval);
                        mode_ss << current_fps << ((interval + step <= frame_desc->dwMaxFrameInterval) ? "," : "");
                        frame_log << current_fps << ((interval + step <= frame_desc->dwMaxFrameInterval) ? "," : "");
                        has_fps = true;
                    }
                } else if (frame_desc->dwDefaultFrameInterval > 0) {
                    const auto current_fps = (10000000 / frame_desc->dwDefaultFrameInterval);
                    mode_ss << current_fps;
                    frame_log << current_fps;
                    has_fps = true;
                }
                
                if (!has_fps) {
                    // Fallback if no interval info is provided
                    mode_ss << "30";
                    frame_log << "30(fallback)";
                }

                LOGI("%s", frame_log.str().c_str());
                const auto mode = mode_ss.str();
                if (seen_modes.insert(mode).second) {
                    ss << mode << ";";
                }
                frame_desc = frame_desc->next;
            }
        }
        format_desc = format_desc->next;
    }
    return env->NewStringUTF(ss.str().c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_net_d7z_net_oss_uvc_UvcStreamingService_attachServiceCallback(JNIEnv *env, jobject thiz) {
    refresh_java_callback(env, thiz);
}

extern "C" JNIEXPORT void JNICALL
Java_net_d7z_net_oss_uvc_UvcStreamingService_detachServiceCallback(JNIEnv *env, jobject thiz) {
    clear_java_callback(env);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_net_d7z_net_oss_uvc_UvcStreamingService_startUVC(JNIEnv *env, jobject thiz, jint fd, jobject buffer, jint width, jint height, jint fps, jstring formatName) {
    auto ctx = get_camera_context(fd);
    if (!ctx || !buffer) return JNI_FALSE;
    const char *requested_format_chars = formatName ? env->GetStringUTFChars(formatName, nullptr) : nullptr;
    std::string requested_format_storage = requested_format_chars ? requested_format_chars : "MJPG";
    if (requested_format_chars) env->ReleaseStringUTFChars(formatName, requested_format_chars);
    const char *requested_format = requested_format_storage.c_str();

    auto *buffer_ptr = (uint8_t*)env->GetDirectBufferAddress(buffer);
    const jlong buffer_capacity = env->GetDirectBufferCapacity(buffer);
    if (!buffer_ptr || buffer_capacity <= 0) {
        LOGE("Native[%d]: Invalid direct buffer", fd);
        return JNI_FALSE;
    }

    LOGI("Native[%d]: startUVC request format=%s width=%d height=%d fps=%d bufferCapacity=%lld",
         fd, requested_format, width, height, fps, static_cast<long long>(buffer_capacity));

    {
        std::lock_guard<std::recursive_mutex> lock(ctx->buffer_mutex);
        if (ctx->java_buffer) env->DeleteGlobalRef(ctx->java_buffer);
        ctx->java_buffer = env->NewGlobalRef(buffer);
        ctx->buffer_ptr = buffer_ptr;
        ctx->buffer_capacity = buffer_capacity;
        ctx->active_format = requested_format;
    }

    std::unique_lock<std::mutex> uvc_lock(ctx->uvc_mutex);
    if (ctx->cleaned_up || !ctx->devh) return JNI_FALSE;

    uvc_stop_streaming(ctx->devh);

    uvc_lock.unlock();
    std::this_thread::sleep_for(std::chrono::milliseconds(250));
    uvc_lock.lock();

    if (ctx->cleaned_up || !ctx->devh || !ctx->buffer_ptr) return JNI_FALSE;

    uvc_stream_ctrl_t ctrl;
    uvc_error_t res = negotiate_stream_ctrl(ctx->devh, &ctrl, fd, width, height, fps, requested_format);
    
    if (res != UVC_SUCCESS) {
        LOGE("Native[%d]: Failed to get stream ctrl (%s), retrying...", fd, uvc_strerror(res));
        uvc_lock.unlock();
        std::this_thread::sleep_for(std::chrono::milliseconds(200));
        uvc_lock.lock();
        if (ctx->cleaned_up || !ctx->devh || !ctx->buffer_ptr) return JNI_FALSE;
        res = negotiate_stream_ctrl(ctx->devh, &ctrl, fd, width, height, fps, requested_format);
    }

    if (res == UVC_SUCCESS) {
        res = uvc_start_streaming(ctx->devh, &ctrl, frame_callback, (void*)ctx.get(), 0);
        if (res == UVC_SUCCESS) {
            LOGI("Native[%d]: Streaming started %s at %dx%d@%d", fd, requested_format, width, height, fps);
            return JNI_TRUE;
        } else {
            LOGE("Native[%d]: Failed to start streaming: %s", fd, uvc_strerror(res));
        }
    } else {
        LOGE("Native[%d]: Final fail to get stream ctrl: %s", fd, uvc_strerror(res));
    }
    return JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_net_d7z_net_oss_uvc_UvcStreamingService_stopUVC(JNIEnv *env, jobject thiz, jint fd) {
    auto ctx = get_camera_context(fd);
    if (ctx) {
        std::lock_guard<std::mutex> lock(ctx->uvc_mutex);
        if (ctx->cleaned_up || !ctx->devh) return;
        LOGI("Native[%d]: stopUVC requested", fd);
        uvc_stop_streaming(ctx->devh);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_net_d7z_net_oss_uvc_UvcStreamingService_releaseUVC(JNIEnv *env, jobject thiz, jint fd) {
    std::shared_ptr<CameraContext> target_ctx;
    {
        std::lock_guard<std::mutex> lock(g_map_mutex);
        auto it = g_camera_map.find(fd);
        if (it != g_camera_map.end()) {
            target_ctx = it->second;
        }
    }
    
    if (target_ctx) {
        LOGI("Native[%d]: releaseUVC requested", fd);
        target_ctx->cleanup(env);
        std::lock_guard<std::recursive_mutex> buffer_lock(target_ctx->buffer_mutex);
        {
            std::lock_guard<std::mutex> lock(g_map_mutex);
            g_camera_map.erase(fd);
        }
    }

}
