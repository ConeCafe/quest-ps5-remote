#define XR_USE_PLATFORM_ANDROID
#define XR_USE_GRAPHICS_API_OPENGL_ES

#include <jni.h>
#include <android/log.h>
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <openxr/openxr.h>
#include <openxr/openxr_platform.h>

#include <atomic>
#include <cmath>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#define LOG_TAG "QuestPS5XR"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct Vec3 {
    float x, y, z;
};

struct Quat {
    float x, y, z, w;
};

static Quat quatFromYawPitch(float yaw, float pitch) {
    float cy = cosf(yaw * 0.5f);
    float sy = sinf(yaw * 0.5f);
    float cp = cosf(pitch * 0.5f);
    float sp = sinf(pitch * 0.5f);
    return {cp * sy * 0.0f + cy * sp, sy * cp, -sy * sp, cy * cp};
}

static Quat quatConj(Quat q) {
    return {-q.x, -q.y, -q.z, q.w};
}

static Vec3 quatRotate(Quat q, Vec3 v) {
    // q * (v, 0) * conj(q)
    float tx = 2.0f * (q.y * v.z - q.z * v.y);
    float ty = 2.0f * (q.z * v.x - q.x * v.z);
    float tz = 2.0f * (q.x * v.y - q.y * v.x);
    return {
        v.x + q.w * tx + (q.y * tz - q.z * ty),
        v.y + q.w * ty + (q.z * tx - q.x * tz),
        v.z + q.w * tz + (q.x * ty - q.y * tx)
    };
}

static float extractYaw(const XrQuaternionf& q) {
    float siny = 2.0f * (q.w * q.y + q.x * q.z);
    float cosy = 1.0f - 2.0f * (q.y * q.y + q.z * q.z);
    return atan2f(siny, cosy);
}

static JavaVM* gVm = nullptr;

class XrCinemaSession {
public:
    std::atomic<bool> running{false};
    std::atomic<bool> videoActive{false};
    std::atomic<bool> hudVisible{true};
    std::atomic<bool> recenterRequested{true};

    // Adjustable 3D Cinema parameters
    std::atomic<float> screenDistance{2.6f};   // meters
    std::atomic<float> screenWidth{3.4f};      // meters (~155" cinema)
    std::atomic<float> screenCurvature{0.65f}; // 0.0 (flat) .. 1.0 (deep curve)
    std::atomic<float> passthroughOpacity{0.35f};

    // Stereo haptics targets (set from HapticsEngine)
    std::atomic<float> hapticLeftAmp{0.0f};
    std::atomic<float> hapticRightAmp{0.0f};
    std::atomic<float> hapticFreqHz{160.0f};
    std::atomic<bool> hapticDirty{false};
    std::atomic<int64_t> hapticLastUpdateNs{0};
    bool hapticActiveL = false;
    bool hapticActiveR = false;

    bool start(JNIEnv* env, jobject activityObj, jobject callbackObj) {
        if (running.exchange(true)) return true;
        activityRef = env->NewGlobalRef(activityObj);
        callbackRef = env->NewGlobalRef(callbackObj);

        jclass cbCls = env->GetObjectClass(callbackObj);
        onSurfacesReadyMid = env->GetMethodID(
            cbCls, "onXrSurfacesReady", "(Landroid/view/Surface;Landroid/view/Surface;)V");
        onTouchInputMid = env->GetMethodID(
            cbCls, "onXrTouchInput", "(IFFFFZZFFZ)V");
        onErrorMid = env->GetMethodID(
            cbCls, "onXrError", "(Ljava/lang/String;)V");
        onExitMid = env->GetMethodID(cbCls, "onXrSessionEnded", "()V");
        env->DeleteLocalRef(cbCls);

        worker = std::thread([this]() { runLoop(); });
        return true;
    }

    void stop() {
        running.store(false);
        if (worker.joinable()) {
            worker.join();
        }
    }

private:
    jobject activityRef = nullptr;
    jobject callbackRef = nullptr;
    jmethodID onSurfacesReadyMid = nullptr;
    jmethodID onTouchInputMid = nullptr;
    jmethodID onErrorMid = nullptr;
    jmethodID onExitMid = nullptr;

    std::thread worker;

    // EGL
    EGLDisplay eglDisplay = EGL_NO_DISPLAY;
    EGLConfig eglConfig = nullptr;
    EGLContext eglContext = EGL_NO_CONTEXT;
    EGLSurface eglSurface = EGL_NO_SURFACE;

    // OpenXR core
    XrInstance instance = XR_NULL_HANDLE;
    XrSystemId systemId = XR_NULL_SYSTEM_ID;
    XrSession session = XR_NULL_HANDLE;
    XrSpace localSpace = XR_NULL_HANDLE;
    XrSpace viewSpace = XR_NULL_HANDLE;
    XrSessionState sessionState = XR_SESSION_STATE_UNKNOWN;
    bool sessionRunning = false;

    // Extensions
    bool hasCylinder = false;
    bool hasPassthrough = false;
    bool hasImageLayout = false;
    bool hasLayerSettings = false;
    PFN_xrCreateSwapchainAndroidSurfaceKHR pfnCreateAndroidSurface = nullptr;
    PFN_xrCreatePassthroughFB pfnCreatePassthrough = nullptr;
    PFN_xrDestroyPassthroughFB pfnDestroyPassthrough = nullptr;
    PFN_xrPassthroughStartFB pfnPassthroughStart = nullptr;
    PFN_xrCreatePassthroughLayerFB pfnCreatePassthroughLayer = nullptr;
    PFN_xrDestroyPassthroughLayerFB pfnDestroyPassthroughLayer = nullptr;
    PFN_xrPassthroughLayerResumeFB pfnPassthroughLayerResume = nullptr;
    PFN_xrPassthroughLayerSetStyleFB pfnPassthroughLayerSetStyle = nullptr;

    XrPassthroughFB passthrough = XR_NULL_HANDLE;
    XrPassthroughLayerFB passthroughLayer = XR_NULL_HANDLE;
    float appliedPtOpacity = -1.0f;

    // Swapchains (Android Surface-backed: zero-copy MediaCodec + Canvas HUD)
    XrSwapchain videoSwapchain = XR_NULL_HANDLE;
    jobject videoSurfaceRef = nullptr;
    int videoW = 1920;
    int videoH = 1080;

    XrSwapchain hudSwapchain = XR_NULL_HANDLE;
    jobject hudSurfaceRef = nullptr;
    int hudW = 1280;
    int hudH = 720;

    // Anchor pose in localSpace
    Vec3 anchorPos{0.0f, 0.0f, 0.0f};
    float anchorYaw = 0.0f;
    bool anchorInitialized = false;

    // OpenXR Actions (Quest Touch / Touch Plus)
    XrActionSet actionSet = XR_NULL_HANDLE;
    XrAction actA = XR_NULL_HANDLE;
    XrAction actB = XR_NULL_HANDLE;
    XrAction actX = XR_NULL_HANDLE;
    XrAction actY = XR_NULL_HANDLE;
    XrAction actMenu = XR_NULL_HANDLE;
    XrAction actLeftTrigger = XR_NULL_HANDLE;
    XrAction actRightTrigger = XR_NULL_HANDLE;
    XrAction actLeftGrip = XR_NULL_HANDLE;
    XrAction actRightGrip = XR_NULL_HANDLE;
    XrAction actLeftStick = XR_NULL_HANDLE;
    XrAction actRightStick = XR_NULL_HANDLE;
    XrAction actLeftStickClick = XR_NULL_HANDLE;
    XrAction actRightStickClick = XR_NULL_HANDLE;
    XrAction actLeftAim = XR_NULL_HANDLE;
    XrAction actRightAim = XR_NULL_HANDLE;
    XrAction actHapticLeft = XR_NULL_HANDLE;
    XrAction actHapticRight = XR_NULL_HANDLE;
    XrSpace leftAimSpace = XR_NULL_HANDLE;
    XrSpace rightAimSpace = XR_NULL_HANDLE;

    void notifyError(JNIEnv* env, const std::string& msg) {
        LOGE("%s", msg.c_str());
        if (callbackRef && onErrorMid) {
            jstring jmsg = env->NewStringUTF(msg.c_str());
            env->CallVoidMethod(callbackRef, onErrorMid, jmsg);
            env->DeleteLocalRef(jmsg);
        }
    }

    bool initEgl() {
        eglDisplay = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL_NO_DISPLAY) return false;
        EGLint maj = 0, min = 0;
        if (!eglInitialize(eglDisplay, &maj, &min)) return false;

        const EGLint cfgAttribs[] = {
            EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
            EGL_NONE
        };
        EGLint numCfg = 0;
        if (!eglChooseConfig(eglDisplay, cfgAttribs, &eglConfig, 1, &numCfg) || numCfg < 1) {
            return false;
        }
        const EGLint ctxAttribs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
        eglContext = eglCreateContext(eglDisplay, eglConfig, EGL_NO_CONTEXT, ctxAttribs);
        if (eglContext == EGL_NO_CONTEXT) return false;

        const EGLint pbAttribs[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
        eglSurface = eglCreatePbufferSurface(eglDisplay, eglConfig, pbAttribs);
        if (eglSurface == EGL_NO_SURFACE) return false;

        return eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext) == EGL_TRUE;
    }

    bool initOpenXr(JNIEnv* env) {
        PFN_xrInitializeLoaderKHR pfnInitLoader = nullptr;
        xrGetInstanceProcAddr(XR_NULL_HANDLE, "xrInitializeLoaderKHR",
                              reinterpret_cast<PFN_xrVoidFunction*>(&pfnInitLoader));
        if (pfnInitLoader) {
            XrLoaderInitInfoAndroidKHR loaderInfo{XR_TYPE_LOADER_INIT_INFO_ANDROID_KHR};
            loaderInfo.applicationVM = gVm;
            loaderInfo.applicationContext = activityRef;
            XrResult lr = pfnInitLoader(reinterpret_cast<const XrLoaderInitInfoBaseHeaderKHR*>(&loaderInfo));
            if (XR_FAILED(lr)) {
                notifyError(env, "xrInitializeLoaderKHR failed: " + std::to_string(lr));
                return false;
            }
        }

        uint32_t extCount = 0;
        xrEnumerateInstanceExtensionProperties(nullptr, 0, &extCount, nullptr);
        std::vector<XrExtensionProperties> avail(extCount, {XR_TYPE_EXTENSION_PROPERTIES});
        xrEnumerateInstanceExtensionProperties(nullptr, extCount, &extCount, avail.data());

        auto supports = [&](const char* name) {
            for (const auto& e : avail) {
                if (strcmp(e.extensionName, name) == 0) return true;
            }
            return false;
        };

        std::vector<const char*> exts;
        exts.push_back(XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME);
        exts.push_back(XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME);
        if (!supports(XR_KHR_ANDROID_SURFACE_SWAPCHAIN_EXTENSION_NAME)) {
            notifyError(env, "Runtime missing XR_KHR_android_surface_swapchain");
            return false;
        }
        exts.push_back(XR_KHR_ANDROID_SURFACE_SWAPCHAIN_EXTENSION_NAME);

        if (supports(XR_KHR_COMPOSITION_LAYER_CYLINDER_EXTENSION_NAME)) {
            exts.push_back(XR_KHR_COMPOSITION_LAYER_CYLINDER_EXTENSION_NAME);
            hasCylinder = true;
        }
        if (supports(XR_FB_PASSTHROUGH_EXTENSION_NAME)) {
            exts.push_back(XR_FB_PASSTHROUGH_EXTENSION_NAME);
            hasPassthrough = true;
        }
        if (supports(XR_FB_COMPOSITION_LAYER_IMAGE_LAYOUT_EXTENSION_NAME)) {
            exts.push_back(XR_FB_COMPOSITION_LAYER_IMAGE_LAYOUT_EXTENSION_NAME);
            hasImageLayout = true;
        }
        if (supports(XR_FB_COMPOSITION_LAYER_SETTINGS_EXTENSION_NAME)) {
            exts.push_back(XR_FB_COMPOSITION_LAYER_SETTINGS_EXTENSION_NAME);
            hasLayerSettings = true;
        }

        XrInstanceCreateInfoAndroidKHR androidCreate{XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR};
        androidCreate.applicationVM = gVm;
        androidCreate.applicationActivity = activityRef;

        XrInstanceCreateInfo instInfo{XR_TYPE_INSTANCE_CREATE_INFO};
        instInfo.next = &androidCreate;
        strncpy(instInfo.applicationInfo.applicationName, "QuestPS5RemoteXR", XR_MAX_APPLICATION_NAME_SIZE - 1);
        instInfo.applicationInfo.applicationVersion = 2;
        strncpy(instInfo.applicationInfo.engineName, "QuestPS5XR", XR_MAX_ENGINE_NAME_SIZE - 1);
        instInfo.applicationInfo.engineVersion = 1;
        instInfo.applicationInfo.apiVersion = XR_MAKE_VERSION(1, 0, 34);
        instInfo.enabledExtensionCount = static_cast<uint32_t>(exts.size());
        instInfo.enabledExtensionNames = exts.data();

        XrResult r = xrCreateInstance(&instInfo, &instance);
        if (XR_FAILED(r)) {
            notifyError(env, "xrCreateInstance failed: " + std::to_string(r));
            return false;
        }

        XrSystemGetInfo sysInfo{XR_TYPE_SYSTEM_GET_INFO};
        sysInfo.formFactor = XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY;
        r = xrGetSystem(instance, &sysInfo, &systemId);
        if (XR_FAILED(r)) {
            notifyError(env, "xrGetSystem failed: " + std::to_string(r));
            return false;
        }

        PFN_xrGetOpenGLESGraphicsRequirementsKHR pfnReq = nullptr;
        xrGetInstanceProcAddr(instance, "xrGetOpenGLESGraphicsRequirementsKHR",
                              reinterpret_cast<PFN_xrVoidFunction*>(&pfnReq));
        if (pfnReq) {
            XrGraphicsRequirementsOpenGLESKHR req{XR_TYPE_GRAPHICS_REQUIREMENTS_OPENGL_ES_KHR};
            pfnReq(instance, systemId, &req);
        }

        XrGraphicsBindingOpenGLESAndroidKHR binding{XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR};
        binding.display = eglDisplay;
        binding.config = eglConfig;
        binding.context = eglContext;

        XrSessionCreateInfo sessInfo{XR_TYPE_SESSION_CREATE_INFO};
        sessInfo.next = &binding;
        sessInfo.systemId = systemId;
        r = xrCreateSession(instance, &sessInfo, &session);
        if (XR_FAILED(r)) {
            notifyError(env, "xrCreateSession failed: " + std::to_string(r));
            return false;
        }

        XrReferenceSpaceCreateInfo refInfo{XR_TYPE_REFERENCE_SPACE_CREATE_INFO};
        refInfo.poseInReferenceSpace = {{0, 0, 0, 1}, {0, 0, 0}};
        refInfo.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_LOCAL;
        xrCreateReferenceSpace(session, &refInfo, &localSpace);

        refInfo.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_VIEW;
        xrCreateReferenceSpace(session, &refInfo, &viewSpace);

        // Android surface swapchains (zero-copy MediaCodec + Canvas HUD)
        xrGetInstanceProcAddr(instance, "xrCreateSwapchainAndroidSurfaceKHR",
                              reinterpret_cast<PFN_xrVoidFunction*>(&pfnCreateAndroidSurface));
        if (!pfnCreateAndroidSurface) {
            notifyError(env, "Failed to load xrCreateSwapchainAndroidSurfaceKHR");
            return false;
        }

        if (!createAndroidSurfaceSwapchain(env, videoW, videoH, &videoSwapchain, &videoSurfaceRef)) {
            notifyError(env, "Failed to create video Android surface swapchain");
            return false;
        }
        if (!createAndroidSurfaceSwapchain(env, hudW, hudH, &hudSwapchain, &hudSurfaceRef)) {
            notifyError(env, "Failed to create HUD Android surface swapchain");
            return false;
        }

        // Passthrough setup
        if (hasPassthrough) {
            xrGetInstanceProcAddr(instance, "xrCreatePassthroughFB", reinterpret_cast<PFN_xrVoidFunction*>(&pfnCreatePassthrough));
            xrGetInstanceProcAddr(instance, "xrDestroyPassthroughFB", reinterpret_cast<PFN_xrVoidFunction*>(&pfnDestroyPassthrough));
            xrGetInstanceProcAddr(instance, "xrPassthroughStartFB", reinterpret_cast<PFN_xrVoidFunction*>(&pfnPassthroughStart));
            xrGetInstanceProcAddr(instance, "xrCreatePassthroughLayerFB", reinterpret_cast<PFN_xrVoidFunction*>(&pfnCreatePassthroughLayer));
            xrGetInstanceProcAddr(instance, "xrDestroyPassthroughLayerFB", reinterpret_cast<PFN_xrVoidFunction*>(&pfnDestroyPassthroughLayer));
            xrGetInstanceProcAddr(instance, "xrPassthroughLayerResumeFB", reinterpret_cast<PFN_xrVoidFunction*>(&pfnPassthroughLayerResume));
            xrGetInstanceProcAddr(instance, "xrPassthroughLayerSetStyleFB", reinterpret_cast<PFN_xrVoidFunction*>(&pfnPassthroughLayerSetStyle));

            if (pfnCreatePassthrough && pfnCreatePassthroughLayer && pfnPassthroughStart && pfnPassthroughLayerResume) {
                XrPassthroughCreateInfoFB ptInfo{XR_TYPE_PASSTHROUGH_CREATE_INFO_FB};
                ptInfo.flags = XR_PASSTHROUGH_IS_RUNNING_AT_CREATION_BIT_FB;
                if (XR_SUCCEEDED(pfnCreatePassthrough(session, &ptInfo, &passthrough))) {
                    XrPassthroughLayerCreateInfoFB ptLayerInfo{XR_TYPE_PASSTHROUGH_LAYER_CREATE_INFO_FB};
                    ptLayerInfo.passthrough = passthrough;
                    ptLayerInfo.purpose = XR_PASSTHROUGH_LAYER_PURPOSE_RECONSTRUCTION_FB;
                    ptLayerInfo.flags = XR_PASSTHROUGH_IS_RUNNING_AT_CREATION_BIT_FB;
                    if (XR_SUCCEEDED(pfnCreatePassthroughLayer(session, &ptLayerInfo, &passthroughLayer))) {
                        pfnPassthroughStart(passthrough);
                        pfnPassthroughLayerResume(passthroughLayer);
                        LOGI("Meta Quest 3 Passthrough active");
                    } else {
                        hasPassthrough = false;
                    }
                } else {
                    hasPassthrough = false;
                }
            } else {
                hasPassthrough = false;
            }
        }

        initActions();

        if (callbackRef && onSurfacesReadyMid) {
            env->CallVoidMethod(callbackRef, onSurfacesReadyMid, videoSurfaceRef, hudSurfaceRef);
        }
        LOGI("OpenXR 3D Cinema initialized (cylinder=%d, passthrough=%d, imageLayout=%d, layerSettings=%d)",
             hasCylinder, hasPassthrough, hasImageLayout, hasLayerSettings);
        return true;
    }

    bool createAndroidSurfaceSwapchain(JNIEnv* env, int w, int h, XrSwapchain* outSc, jobject* outSurfaceRef) {
        // Per XR_KHR_android_surface_swapchain spec:
        // format, sampleCount, faceCount, arraySize, and mipCount MUST be 0.
        const XrSwapchainUsageFlags usageCandidates[] = {
            XR_SWAPCHAIN_USAGE_SAMPLED_BIT | XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT,
            XR_SWAPCHAIN_USAGE_SAMPLED_BIT,
            0
        };

        for (XrSwapchainUsageFlags usage : usageCandidates) {
            XrSwapchainCreateInfo sci{XR_TYPE_SWAPCHAIN_CREATE_INFO};
            sci.createFlags = 0;
            sci.usageFlags = usage;
            sci.format = 0;
            sci.sampleCount = 0;
            sci.width = static_cast<uint32_t>(w);
            sci.height = static_cast<uint32_t>(h);
            sci.faceCount = 0;
            sci.arraySize = 0;
            sci.mipCount = 0;
            jobject localSurface = nullptr;
            XrResult r = pfnCreateAndroidSurface(session, &sci, outSc, &localSurface);
            if (XR_SUCCEEDED(r) && localSurface) {
                LOGI("Created Android Surface Swapchain %dx%d (usage=0x%llx)",
                     w, h, static_cast<unsigned long long>(usage));
                *outSurfaceRef = env->NewGlobalRef(localSurface);
                if (env->GetObjectRefType(localSurface) == JNILocalRefType) {
                    env->DeleteLocalRef(localSurface);
                }
                return true;
            }
            LOGW("xrCreateSwapchainAndroidSurfaceKHR(%dx%d, usage=0x%llx) -> %d",
                 w, h, static_cast<unsigned long long>(usage), r);
        }
        LOGE("xrCreateSwapchainAndroidSurfaceKHR(%dx%d) failed for all usage modes", w, h);
        return false;
    }

    void initActions() {
        XrActionSetCreateInfo setInfo{XR_TYPE_ACTION_SET_CREATE_INFO};
        strcpy(setInfo.actionSetName, "ps5_remote");
        strcpy(setInfo.localizedActionSetName, "PS5 Remote Controls");
        setInfo.priority = 0;
        xrCreateActionSet(instance, &setInfo, &actionSet);

        auto mkAct = [&](XrActionType type, const char* name, XrAction* out) {
            XrActionCreateInfo ci{XR_TYPE_ACTION_CREATE_INFO};
            ci.actionType = type;
            strncpy(ci.actionName, name, XR_MAX_ACTION_NAME_SIZE - 1);
            strncpy(ci.localizedActionName, name, XR_MAX_LOCALIZED_ACTION_NAME_SIZE - 1);
            xrCreateAction(actionSet, &ci, out);
        };

        mkAct(XR_ACTION_TYPE_BOOLEAN_INPUT, "btn_a", &actA);
        mkAct(XR_ACTION_TYPE_BOOLEAN_INPUT, "btn_b", &actB);
        mkAct(XR_ACTION_TYPE_BOOLEAN_INPUT, "btn_x", &actX);
        mkAct(XR_ACTION_TYPE_BOOLEAN_INPUT, "btn_y", &actY);
        mkAct(XR_ACTION_TYPE_BOOLEAN_INPUT, "btn_menu", &actMenu);
        mkAct(XR_ACTION_TYPE_FLOAT_INPUT, "l_trigger", &actLeftTrigger);
        mkAct(XR_ACTION_TYPE_FLOAT_INPUT, "r_trigger", &actRightTrigger);
        mkAct(XR_ACTION_TYPE_FLOAT_INPUT, "l_grip", &actLeftGrip);
        mkAct(XR_ACTION_TYPE_FLOAT_INPUT, "r_grip", &actRightGrip);
        mkAct(XR_ACTION_TYPE_VECTOR2F_INPUT, "l_stick", &actLeftStick);
        mkAct(XR_ACTION_TYPE_VECTOR2F_INPUT, "r_stick", &actRightStick);
        mkAct(XR_ACTION_TYPE_BOOLEAN_INPUT, "l_stick_click", &actLeftStickClick);
        mkAct(XR_ACTION_TYPE_BOOLEAN_INPUT, "r_stick_click", &actRightStickClick);
        mkAct(XR_ACTION_TYPE_POSE_INPUT, "l_aim", &actLeftAim);
        mkAct(XR_ACTION_TYPE_POSE_INPUT, "r_aim", &actRightAim);
        mkAct(XR_ACTION_TYPE_VIBRATION_OUTPUT, "haptic_l", &actHapticLeft);
        mkAct(XR_ACTION_TYPE_VIBRATION_OUTPUT, "haptic_r", &actHapticRight);

        auto toPath = [&](const char* s) {
            XrPath p = XR_NULL_PATH;
            xrStringToPath(instance, s, &p);
            return p;
        };

        std::vector<XrActionSuggestedBinding> bindings = {
            {actA, toPath("/user/hand/right/input/a/click")},
            {actB, toPath("/user/hand/right/input/b/click")},
            {actX, toPath("/user/hand/left/input/x/click")},
            {actY, toPath("/user/hand/left/input/y/click")},
            {actMenu, toPath("/user/hand/left/input/menu/click")},
            {actLeftTrigger, toPath("/user/hand/left/input/trigger/value")},
            {actRightTrigger, toPath("/user/hand/right/input/trigger/value")},
            {actLeftGrip, toPath("/user/hand/left/input/squeeze/value")},
            {actRightGrip, toPath("/user/hand/right/input/squeeze/value")},
            {actLeftStick, toPath("/user/hand/left/input/thumbstick")},
            {actRightStick, toPath("/user/hand/right/input/thumbstick")},
            {actLeftStickClick, toPath("/user/hand/left/input/thumbstick/click")},
            {actRightStickClick, toPath("/user/hand/right/input/thumbstick/click")},
            {actLeftAim, toPath("/user/hand/left/input/aim/pose")},
            {actRightAim, toPath("/user/hand/right/input/aim/pose")},
            {actHapticLeft, toPath("/user/hand/left/output/haptic")},
            {actHapticRight, toPath("/user/hand/right/output/haptic")}
        };

        XrInteractionProfileSuggestedBinding sugg{XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING};
        sugg.interactionProfile = toPath("/interaction_profiles/oculus/touch_controller");
        sugg.countSuggestedBindings = static_cast<uint32_t>(bindings.size());
        sugg.suggestedBindings = bindings.data();
        xrSuggestInteractionProfileBindings(instance, &sugg);

        XrSessionActionSetsAttachInfo attach{XR_TYPE_SESSION_ACTION_SETS_ATTACH_INFO};
        attach.countActionSets = 1;
        attach.actionSets = &actionSet;
        xrAttachSessionActionSets(session, &attach);

        XrActionSpaceCreateInfo spaceCi{XR_TYPE_ACTION_SPACE_CREATE_INFO};
        spaceCi.poseInActionSpace = {{0, 0, 0, 1}, {0, 0, 0}};
        spaceCi.action = actLeftAim;
        xrCreateActionSpace(session, &spaceCi, &leftAimSpace);
        spaceCi.action = actRightAim;
        xrCreateActionSpace(session, &spaceCi, &rightAimSpace);
    }

    void pollEvents() {
        XrEventDataBuffer ev{XR_TYPE_EVENT_DATA_BUFFER};
        while (xrPollEvent(instance, &ev) == XR_SUCCESS) {
            if (ev.type == XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED) {
                auto* sc = reinterpret_cast<XrEventDataSessionStateChanged*>(&ev);
                sessionState = sc->state;
                LOGI("OpenXR session state -> %d", static_cast<int>(sessionState));
                if (sessionState == XR_SESSION_STATE_READY) {
                    XrSessionBeginInfo bi{XR_TYPE_SESSION_BEGIN_INFO};
                    bi.primaryViewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
                    if (XR_SUCCEEDED(xrBeginSession(session, &bi))) {
                        sessionRunning = true;
                        recenterRequested.store(true);
                    }
                } else if (sessionState == XR_SESSION_STATE_STOPPING) {
                    xrEndSession(session);
                    sessionRunning = false;
                } else if (sessionState == XR_SESSION_STATE_EXITING ||
                           sessionState == XR_SESSION_STATE_LOSS_PENDING) {
                    running.store(false);
                }
            } else if (ev.type == XR_TYPE_EVENT_DATA_REFERENCE_SPACE_CHANGE_PENDING) {
                recenterRequested.store(true);
            }
            ev = {XR_TYPE_EVENT_DATA_BUFFER};
        }
    }

    bool raycastQuad(XrSpace aimSpace, XrTime time, const XrPosef& quadPose, float quadW, float quadH,
                     float& outU, float& outV) {
        if (aimSpace == XR_NULL_HANDLE) return false;
        XrSpaceLocation loc{XR_TYPE_SPACE_LOCATION};
        if (XR_FAILED(xrLocateSpace(aimSpace, localSpace, time, &loc))) return false;
        const XrSpaceLocationFlags need = XR_SPACE_LOCATION_POSITION_VALID_BIT | XR_SPACE_LOCATION_ORIENTATION_VALID_BIT;
        if ((loc.locationFlags & need) != need) return false;

        Vec3 rayOrig{loc.pose.position.x, loc.pose.position.y, loc.pose.position.z};
        Quat aimQ{loc.pose.orientation.x, loc.pose.orientation.y, loc.pose.orientation.z, loc.pose.orientation.w};
        Vec3 rayDir = quatRotate(aimQ, {0.0f, 0.0f, -1.0f});

        Quat invQuad = quatConj({quadPose.orientation.x, quadPose.orientation.y, quadPose.orientation.z, quadPose.orientation.w});
        Vec3 relOrig{rayOrig.x - quadPose.position.x, rayOrig.y - quadPose.position.y, rayOrig.z - quadPose.position.z};
        Vec3 localOrig = quatRotate(invQuad, relOrig);
        Vec3 localDir = quatRotate(invQuad, rayDir);

        if (fabsf(localDir.z) < 1e-4f) return false;
        float t = -localOrig.z / localDir.z;
        if (t < 0.05f || t > 10.0f) return false;

        float hx = localOrig.x + t * localDir.x;
        float hy = localOrig.y + t * localDir.y;
        float u = (hx / quadW) + 0.5f;
        float v = 0.5f - (hy / quadH);
        if (u >= 0.0f && u <= 1.0f && v >= 0.0f && v <= 1.0f) {
            outU = u;
            outV = v;
            return true;
        }
        return false;
    }

    void syncTouchAndHaptics(JNIEnv* env, XrTime predictedTime, const XrPosef& hudPose,
                             float hudQuadW, float hudQuadH, bool hudOn) {
        if (sessionState != XR_SESSION_STATE_FOCUSED) return;

        XrActiveActionSet active{actionSet, XR_NULL_PATH};
        XrActionsSyncInfo syncInfo{XR_TYPE_ACTIONS_SYNC_INFO};
        syncInfo.countActiveActionSets = 1;
        syncInfo.activeActionSets = &active;
        if (XR_FAILED(xrSyncActions(session, &syncInfo))) return;

        auto getBool = [&](XrAction act) -> bool {
            XrActionStateGetInfo gi{XR_TYPE_ACTION_STATE_GET_INFO};
            gi.action = act;
            XrActionStateBoolean st{XR_TYPE_ACTION_STATE_BOOLEAN};
            return XR_SUCCEEDED(xrGetActionStateBoolean(session, &gi, &st)) && st.isActive && st.currentState;
        };
        auto getFloat = [&](XrAction act) -> float {
            XrActionStateGetInfo gi{XR_TYPE_ACTION_STATE_GET_INFO};
            gi.action = act;
            XrActionStateFloat st{XR_TYPE_ACTION_STATE_FLOAT};
            return (XR_SUCCEEDED(xrGetActionStateFloat(session, &gi, &st)) && st.isActive) ? st.currentState : 0.0f;
        };
        auto getVec2 = [&](XrAction act) -> XrVector2f {
            XrActionStateGetInfo gi{XR_TYPE_ACTION_STATE_GET_INFO};
            gi.action = act;
            XrActionStateVector2f st{XR_TYPE_ACTION_STATE_VECTOR2F};
            return (XR_SUCCEEDED(xrGetActionStateVector2f(session, &gi, &st)) && st.isActive)
                ? st.currentState : XrVector2f{0.0f, 0.0f};
        };

        int mask = 0;
        if (getBool(actA)) mask |= (1 << 0);
        if (getBool(actB)) mask |= (1 << 1);
        if (getBool(actX)) mask |= (1 << 2);
        if (getBool(actY)) mask |= (1 << 3);
        if (getBool(actMenu)) mask |= (1 << 4);
        if (getBool(actLeftStickClick)) mask |= (1 << 5);
        if (getBool(actRightStickClick)) mask |= (1 << 6);

        float lt = getFloat(actLeftTrigger);
        float rt = getFloat(actRightTrigger);
        float lg = getFloat(actLeftGrip);
        float rg = getFloat(actRightGrip);
        if (lg > 0.55f) mask |= (1 << 9);
        if (rg > 0.55f) mask |= (1 << 10);

        XrVector2f ls = getVec2(actLeftStick);
        XrVector2f rs = getVec2(actRightStick);

        // Raycast HUD quad if visible
        float ptrU = -1.0f, ptrV = -1.0f;
        bool ptrClick = false;
        if (hudOn) {
            if (raycastQuad(rightAimSpace, predictedTime, hudPose, hudQuadW, hudQuadH, ptrU, ptrV)) {
                ptrClick = (rt > 0.65f);
            } else if (raycastQuad(leftAimSpace, predictedTime, hudPose, hudQuadW, hudQuadH, ptrU, ptrV)) {
                ptrClick = (lt > 0.65f);
            }
        }

        // Encode analog triggers into mask bits 16..23 (lt) and 24..31 (rt)
        int ltByte = static_cast<int>(fminf(fmaxf(lt, 0.0f), 1.0f) * 255.0f) & 0xff;
        int rtByte = static_cast<int>(fminf(fmaxf(rt, 0.0f), 1.0f) * 255.0f) & 0xff;
        int packed = (mask & 0xffff) | (ltByte << 16) | (rtByte << 24);

        if (callbackRef && onTouchInputMid) {
            env->CallVoidMethod(
                callbackRef, onTouchInputMid,
                packed,
                ls.x, -ls.y, rs.x, -rs.y,
                (lg > 0.55f), (rg > 0.55f),
                ptrU, ptrV, ptrClick
            );
        }

        // Apply Quest 3 Touch Plus stereo haptics (with 350ms native deadman auto-stop)
        int64_t nowNs = std::chrono::duration_cast<std::chrono::nanoseconds>(
            std::chrono::steady_clock::now().time_since_epoch()).count();
        int64_t lastNs = hapticLastUpdateNs.load();
        float hL = hapticLeftAmp.load();
        float hR = hapticRightAmp.load();
        if (lastNs == 0 || (nowNs - lastNs) > 350'000'000LL) {
            hL = 0.0f;
            hR = 0.0f;
        }
        float freq = hapticFreqHz.load();
        bool dirty = hapticDirty.exchange(false);
        auto applyChannel = [&](XrAction act, float amp, bool& wasActive) {
            XrHapticActionInfo hi{XR_TYPE_HAPTIC_ACTION_INFO};
            hi.action = act;
            if (amp <= 0.04f) {
                if (wasActive || dirty) {
                    xrStopHapticFeedback(session, &hi);
                    wasActive = false;
                }
            } else {
                XrHapticVibration vib{XR_TYPE_HAPTIC_VIBRATION};
                vib.duration = 60'000'000LL;
                vib.frequency = freq > 0.0f ? freq : XR_FREQUENCY_UNSPECIFIED;
                vib.amplitude = fminf(fmaxf(amp, 0.0f), 1.0f);
                xrApplyHapticFeedback(session, &hi, reinterpret_cast<const XrHapticBaseHeader*>(&vib));
                wasActive = true;
            }
        };
        applyChannel(actHapticLeft, hL, hapticActiveL);
        applyChannel(actHapticRight, hR, hapticActiveR);
    }

    void runLoop() {
        JNIEnv* env = nullptr;
        if (gVm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;

        if (!initEgl()) {
            notifyError(env, "EGL initialization failed");
            cleanup(env);
            gVm->DetachCurrentThread();
            return;
        }
        if (!initOpenXr(env)) {
            cleanup(env);
            gVm->DetachCurrentThread();
            return;
        }

        while (running.load()) {
            pollEvents();
            if (!running.load()) break;

            if (!sessionRunning) {
                std::this_thread::sleep_for(std::chrono::milliseconds(20));
                continue;
            }

            XrFrameWaitInfo waitInfo{XR_TYPE_FRAME_WAIT_INFO};
            XrFrameState frameState{XR_TYPE_FRAME_STATE};
            if (XR_FAILED(xrWaitFrame(session, &waitInfo, &frameState))) {
                std::this_thread::sleep_for(std::chrono::milliseconds(10));
                continue;
            }

            XrFrameBeginInfo beginInfo{XR_TYPE_FRAME_BEGIN_INFO};
            xrBeginFrame(session, &beginInfo);

            // Recenter cinema anchor to current head pose on startup or user request
            if (recenterRequested.exchange(false) || !anchorInitialized) {
                XrSpaceLocation headLoc{XR_TYPE_SPACE_LOCATION};
                if (XR_SUCCEEDED(xrLocateSpace(viewSpace, localSpace, frameState.predictedDisplayTime, &headLoc)) &&
                    (headLoc.locationFlags & XR_SPACE_LOCATION_ORIENTATION_VALID_BIT)) {
                    anchorPos = {headLoc.pose.position.x, headLoc.pose.position.y, headLoc.pose.position.z};
                    anchorYaw = extractYaw(headLoc.pose.orientation);
                    anchorInitialized = true;
                }
            }

            const bool isStreaming = videoActive.load();
            const bool showHud = hudVisible.load() || !isStreaming;
            const float dist = screenDistance.load();
            const float width = screenWidth.load();
            const float curve = screenCurvature.load();
            const float ptOp = passthroughOpacity.load();

            Quat yawQ = quatFromYawPitch(anchorYaw, 0.0f);
            Vec3 forward = quatRotate(yawQ, {0.0f, 0.0f, -1.0f});

            // Compute HUD Quad pose (centered in Launcher mode, tucked under screen in Cinema mode)
            XrPosef hudPose{};
            float hudQuadW, hudQuadH;
            if (!isStreaming) {
                hudQuadW = 1.92f;
                hudQuadH = 1.08f;
                hudPose.orientation = {yawQ.x, yawQ.y, yawQ.z, yawQ.w};
                hudPose.position = {
                    anchorPos.x + forward.x * 2.0f,
                    anchorPos.y + 0.02f,
                    anchorPos.z + forward.z * 2.0f
                };
            } else {
                hudQuadW = 1.76f;
                hudQuadH = 0.99f;
                Quat tiltQ = quatFromYawPitch(anchorYaw, 0.22f);
                hudPose.orientation = {tiltQ.x, tiltQ.y, tiltQ.z, tiltQ.w};
                hudPose.position = {
                    anchorPos.x + forward.x * (dist - 0.45f),
                    anchorPos.y - 0.86f,
                    anchorPos.z + forward.z * (dist - 0.45f)
                };
            }

            syncTouchAndHaptics(env, frameState.predictedDisplayTime, hudPose, hudQuadW, hudQuadH, showHud);

            // Submit OpenXR Composition Layers
            std::vector<const XrCompositionLayerBaseHeader*> layers;

            XrCompositionLayerPassthroughFB ptLayer{XR_TYPE_COMPOSITION_LAYER_PASSTHROUGH_FB};
            if (hasPassthrough && passthroughLayer != XR_NULL_HANDLE && ptOp > 0.02f) {
                if (fabsf(ptOp - appliedPtOpacity) > 0.01f && pfnPassthroughLayerSetStyle) {
                    XrPassthroughStyleFB style{XR_TYPE_PASSTHROUGH_STYLE_FB};
                    style.textureOpacityFactor = fminf(fmaxf(ptOp, 0.0f), 1.0f);
                    style.edgeColor = {0.0f, 0.0f, 0.0f, 0.0f};
                    pfnPassthroughLayerSetStyle(passthroughLayer, &style);
                    appliedPtOpacity = ptOp;
                }
                ptLayer.flags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
                ptLayer.space = XR_NULL_HANDLE;
                ptLayer.layerHandle = passthroughLayer;
                layers.push_back(reinterpret_cast<const XrCompositionLayerBaseHeader*>(&ptLayer));
            }

            // Meta compositor super-sampling + sharpening: crisp 1080p video / HUD text on Quest 3 optics
            XrCompositionLayerSettingsFB layerSettings{XR_TYPE_COMPOSITION_LAYER_SETTINGS_FB};
            layerSettings.layerFlags = XR_COMPOSITION_LAYER_SETTINGS_QUALITY_SUPER_SAMPLING_BIT_FB |
                                       XR_COMPOSITION_LAYER_SETTINGS_QUALITY_SHARPENING_BIT_FB;
            XrCompositionLayerImageLayoutFB videoFlip{XR_TYPE_COMPOSITION_LAYER_IMAGE_LAYOUT_FB};
            videoFlip.flags = XR_COMPOSITION_LAYER_IMAGE_LAYOUT_VERTICAL_FLIP_BIT_FB;
            videoFlip.next = hasLayerSettings ? &layerSettings : nullptr;
            XrCompositionLayerImageLayoutFB hudFlip{XR_TYPE_COMPOSITION_LAYER_IMAGE_LAYOUT_FB};
            hudFlip.flags = XR_COMPOSITION_LAYER_IMAGE_LAYOUT_VERTICAL_FLIP_BIT_FB;
            hudFlip.next = hasLayerSettings ? &layerSettings : nullptr;

            XrCompositionLayerCylinderKHR cylLayer{XR_TYPE_COMPOSITION_LAYER_CYLINDER_KHR};
            XrCompositionLayerQuad flatVideoLayer{XR_TYPE_COMPOSITION_LAYER_QUAD};
            if (frameState.shouldRender && isStreaming && videoSwapchain != XR_NULL_HANDLE) {
                if (hasCylinder && curve > 0.05f) {
                    float centralAngle = fminf(fmaxf(curve * 1.35f, 0.08f), 1.65f);
                    float radius = width / centralAngle;
                    float backOffset = radius - dist;
                    cylLayer.next = hasImageLayout ? &videoFlip : nullptr;
                    cylLayer.layerFlags = 0;
                    cylLayer.space = localSpace;
                    cylLayer.eyeVisibility = XR_EYE_VISIBILITY_BOTH;
                    cylLayer.subImage.swapchain = videoSwapchain;
                    cylLayer.subImage.imageRect = {{0, 0}, {videoW, videoH}};
                    cylLayer.subImage.imageArrayIndex = 0;
                    cylLayer.pose.orientation = {yawQ.x, yawQ.y, yawQ.z, yawQ.w};
                    cylLayer.pose.position = {
                        anchorPos.x - forward.x * backOffset,
                        anchorPos.y + 0.08f,
                        anchorPos.z - forward.z * backOffset
                    };
                    cylLayer.radius = radius;
                    cylLayer.centralAngle = centralAngle;
                    cylLayer.aspectRatio = 16.0f / 9.0f;
                    layers.push_back(reinterpret_cast<const XrCompositionLayerBaseHeader*>(&cylLayer));
                } else {
                    flatVideoLayer.next = hasImageLayout ? &videoFlip : nullptr;
                    flatVideoLayer.layerFlags = 0;
                    flatVideoLayer.space = localSpace;
                    flatVideoLayer.eyeVisibility = XR_EYE_VISIBILITY_BOTH;
                    flatVideoLayer.subImage.swapchain = videoSwapchain;
                    flatVideoLayer.subImage.imageRect = {{0, 0}, {videoW, videoH}};
                    flatVideoLayer.subImage.imageArrayIndex = 0;
                    flatVideoLayer.pose.orientation = {yawQ.x, yawQ.y, yawQ.z, yawQ.w};
                    flatVideoLayer.pose.position = {
                        anchorPos.x + forward.x * dist,
                        anchorPos.y + 0.08f,
                        anchorPos.z + forward.z * dist
                    };
                    flatVideoLayer.size = {width, width * (9.0f / 16.0f)};
                    layers.push_back(reinterpret_cast<const XrCompositionLayerBaseHeader*>(&flatVideoLayer));
                }
            }

            XrCompositionLayerQuad hudLayer{XR_TYPE_COMPOSITION_LAYER_QUAD};
            if (frameState.shouldRender && showHud && hudSwapchain != XR_NULL_HANDLE) {
                hudLayer.next = hasImageLayout ? &hudFlip : nullptr;
                hudLayer.layerFlags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
                hudLayer.space = localSpace;
                hudLayer.eyeVisibility = XR_EYE_VISIBILITY_BOTH;
                hudLayer.subImage.swapchain = hudSwapchain;
                hudLayer.subImage.imageRect = {{0, 0}, {hudW, hudH}};
                hudLayer.subImage.imageArrayIndex = 0;
                hudLayer.pose = hudPose;
                hudLayer.size = {hudQuadW, hudQuadH};
                layers.push_back(reinterpret_cast<const XrCompositionLayerBaseHeader*>(&hudLayer));
            }

            XrFrameEndInfo endInfo{XR_TYPE_FRAME_END_INFO};
            endInfo.displayTime = frameState.predictedDisplayTime;
            endInfo.environmentBlendMode = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
            endInfo.layerCount = static_cast<uint32_t>(layers.size());
            endInfo.layers = layers.empty() ? nullptr : layers.data();
            XrResult endRes = xrEndFrame(session, &endInfo);
            if (XR_FAILED(endRes)) {
                static int endErrLogged = 0;
                if (endErrLogged < 5) {
                    LOGW("xrEndFrame -> %d (layers=%zu)", endRes, layers.size());
                    endErrLogged++;
                }
            }
        }

        if (callbackRef && onExitMid) {
            env->CallVoidMethod(callbackRef, onExitMid);
        }
        cleanup(env);
        gVm->DetachCurrentThread();
    }

    void cleanup(JNIEnv* env) {
        if (leftAimSpace != XR_NULL_HANDLE) { xrDestroySpace(leftAimSpace); leftAimSpace = XR_NULL_HANDLE; }
        if (rightAimSpace != XR_NULL_HANDLE) { xrDestroySpace(rightAimSpace); rightAimSpace = XR_NULL_HANDLE; }
        if (actionSet != XR_NULL_HANDLE) { xrDestroyActionSet(actionSet); actionSet = XR_NULL_HANDLE; }
        if (passthroughLayer != XR_NULL_HANDLE && pfnDestroyPassthroughLayer) {
            pfnDestroyPassthroughLayer(passthroughLayer);
            passthroughLayer = XR_NULL_HANDLE;
        }
        if (passthrough != XR_NULL_HANDLE && pfnDestroyPassthrough) {
            pfnDestroyPassthrough(passthrough);
            passthrough = XR_NULL_HANDLE;
        }
        if (videoSwapchain != XR_NULL_HANDLE) { xrDestroySwapchain(videoSwapchain); videoSwapchain = XR_NULL_HANDLE; }
        if (hudSwapchain != XR_NULL_HANDLE) { xrDestroySwapchain(hudSwapchain); hudSwapchain = XR_NULL_HANDLE; }
        if (localSpace != XR_NULL_HANDLE) { xrDestroySpace(localSpace); localSpace = XR_NULL_HANDLE; }
        if (viewSpace != XR_NULL_HANDLE) { xrDestroySpace(viewSpace); viewSpace = XR_NULL_HANDLE; }
        if (session != XR_NULL_HANDLE) { xrDestroySession(session); session = XR_NULL_HANDLE; }
        if (instance != XR_NULL_HANDLE) { xrDestroyInstance(instance); instance = XR_NULL_HANDLE; }

        if (eglDisplay != EGL_NO_DISPLAY) {
            eglMakeCurrent(eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            if (eglSurface != EGL_NO_SURFACE) eglDestroySurface(eglDisplay, eglSurface);
            if (eglContext != EGL_NO_CONTEXT) eglDestroyContext(eglDisplay, eglContext);
            eglTerminate(eglDisplay);
            eglDisplay = EGL_NO_DISPLAY;
        }

        if (videoSurfaceRef) { env->DeleteGlobalRef(videoSurfaceRef); videoSurfaceRef = nullptr; }
        if (hudSurfaceRef) { env->DeleteGlobalRef(hudSurfaceRef); hudSurfaceRef = nullptr; }
        if (activityRef) { env->DeleteGlobalRef(activityRef); activityRef = nullptr; }
        if (callbackRef) { env->DeleteGlobalRef(callbackRef); callbackRef = nullptr; }
    }
};

static std::mutex gSessionMutex;
static XrCinemaSession* gSession = nullptr;

} // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    gVm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_questps5_remote_xr_XrCinemaEngine_nativeStart(
    JNIEnv* env, jobject /*thiz*/, jobject activity, jobject callback) {
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) {
        gSession->stop();
        delete gSession;
        gSession = nullptr;
    }
    gSession = new XrCinemaSession();
    return gSession->start(env, activity, callback) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_questps5_remote_xr_XrCinemaEngine_nativeStop(JNIEnv*, jobject) {
    XrCinemaSession* s = nullptr;
    {
        std::lock_guard<std::mutex> lock(gSessionMutex);
        s = gSession;
        gSession = nullptr;
    }
    if (s) {
        s->stop();
        delete s;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_questps5_remote_xr_XrCinemaEngine_nativeSetCinemaState(
    JNIEnv*, jobject,
    jboolean videoActive, jboolean hudVisible,
    jfloat screenWidth, jfloat screenDistance,
    jfloat screenCurvature, jfloat passthroughOpacity) {
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (!gSession) return;
    gSession->videoActive.store(videoActive == JNI_TRUE);
    gSession->hudVisible.store(hudVisible == JNI_TRUE);
    gSession->screenWidth.store(screenWidth);
    gSession->screenDistance.store(screenDistance);
    gSession->screenCurvature.store(screenCurvature);
    gSession->passthroughOpacity.store(passthroughOpacity);
}

extern "C" JNIEXPORT void JNICALL
Java_com_questps5_remote_xr_XrCinemaEngine_nativeRecenter(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) gSession->recenterRequested.store(true);
}

extern "C" JNIEXPORT void JNICALL
Java_com_questps5_remote_xr_XrCinemaEngine_nativeSetStereoHaptics(
    JNIEnv*, jobject, jfloat leftAmp, jfloat rightAmp, jfloat freqHz) {
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (!gSession) return;
    gSession->hapticLeftAmp.store(leftAmp);
    gSession->hapticRightAmp.store(rightAmp);
    gSession->hapticFreqHz.store(freqHz);
    int64_t nowNs = std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
    gSession->hapticLastUpdateNs.store((leftAmp > 0.04f || rightAmp > 0.04f) ? nowNs : 0);
    gSession->hapticDirty.store(true);
}
