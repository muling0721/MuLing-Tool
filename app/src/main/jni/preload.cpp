#include <jni.h>
#include <dlfcn.h>
#include <android/log.h>

#define LOG_TAG "MuLingPreload"

extern "C" {

/**
 * 用 RTLD_GLOBAL 预加载一个 so。
 *
 * ffmpeg-kit 的 libavcodec.so 引用了 libc++_shared 里的符号，但它自己的
 * DT_NEEDED 里没有列 libc++_shared，用 System.loadLibrary 加载的库只在
 * 本地符号组里，后面的库看不到这些符号，就会报
 * "cannot locate symbol __gxx_personality_v0"。
 */
JNIEXPORT jboolean JNICALL
Java_com_ncmdump_app_NcmCrypt_nativeGlobalLoad(JNIEnv *env, jclass, jstring path) {
    if (path == nullptr) return JNI_FALSE;
    const char *p = env->GetStringUTFChars(path, nullptr);
    void *handle = dlopen(p, RTLD_NOW | RTLD_GLOBAL);
    if (handle == nullptr) {
        const char *err = dlerror();
        __android_log_print(ANDROID_LOG_WARN, LOG_TAG, "dlopen %s failed: %s",
                            p, err ? err : "unknown");
    }
    env->ReleaseStringUTFChars(path, p);
    return handle != nullptr ? JNI_TRUE : JNI_FALSE;
}

}
