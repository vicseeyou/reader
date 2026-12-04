#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <link.h>
#include <stdint.h>
#include <string.h>

#define TAG "FanqieSign"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

/*
 * 与 unidbg IdleFQ 完全一致的调用方式：
 *   module.callFunction(emulator, 1477760L, url, header)
 * 参数是 C 字符串，返回值也是 C 字符串。
 */
#define SIGN_OFFSET 1477760UL

typedef const char *(*sign_fn)(const char *, const char *);

static uintptr_t g_base = 0;

static int find_lib(struct dl_phdr_info *info, size_t size, void *data) {
    (void) size;
    (void) data;
    if (info->dlpi_name && strstr(info->dlpi_name, "libmetasec_ml.so")) {
        g_base = (uintptr_t) info->dlpi_addr;
        LOGI("libmetasec_ml.so base=%p", (void *) g_base);
        return 1;
    }
    return 0;
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) vm;
    (void) reserved;
    return JNI_VERSION_1_6;
}

JNIEXPORT jstring JNICALL
Java_com_vicsee_fanqiereader_NativeSigner_nativeSign(JNIEnv *env, jclass clazz,
                                               jstring url, jstring header) {
    (void) clazz;
    if (!g_base) dl_iterate_phdr(find_lib, NULL);
    if (!g_base) {
        LOGE("libmetasec_ml.so 未加载");
        return (*env)->NewStringUTF(env, "");
    }

    const char *u = (*env)->GetStringUTFChars(env, url, NULL);
    const char *h = (*env)->GetStringUTFChars(env, header, NULL);
    if (!u || !h) {
        if (u) (*env)->ReleaseStringUTFChars(env, url, u);
        if (h) (*env)->ReleaseStringUTFChars(env, header, h);
        return (*env)->NewStringUTF(env, "");
    }

    sign_fn fn = (sign_fn) (g_base + SIGN_OFFSET);
    const char *out = fn(u, h);

    (*env)->ReleaseStringUTFChars(env, url, u);
    (*env)->ReleaseStringUTFChars(env, header, h);

    if (!out) {
        LOGE("原生签名返回 null");
        return (*env)->NewStringUTF(env, "");
    }
    return (*env)->NewStringUTF(env, out);
}
