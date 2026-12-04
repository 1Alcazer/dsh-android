#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include "../include/dsh_hybrid.h"

#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

extern "C" {
typedef int (*java_http_fn_t)(
    const char* method,
    const char* url,
    const char* headers_json,
    const uint8_t* body_ptr,
    size_t body_len,
    void* stream_ctx,
    void (*chunk_cb)(void*, const uint8_t*, size_t),
    int* out_status,
    uint8_t** out_buf,
    size_t* out_len
);
void dsh_register_java_http_fn(java_http_fn_t cb);
int dsh_server_start(const char* host, uint16_t port, const char* workspace, const char* data_dir, const char* token);
int dsh_server_port(void);
void dsh_server_stop(void);
}

static JavaVM* g_jvm = nullptr;
static jclass g_native_core_cls = nullptr;
static jmethodID g_mid_https = nullptr;

struct ChunkBridge {
    void* ctx;
    void (*cb)(void*, const uint8_t*, size_t);
};

static int jni_http_trampoline(
    const char* method,
    const char* url,
    const char* headers_json,
    const uint8_t* body_ptr,
    size_t body_len,
    void* stream_ctx,
    void (*chunk_cb)(void*, const uint8_t*, size_t),
    int* out_status,
    uint8_t** out_buf,
    size_t* out_len
) {
    if (!g_jvm || !g_native_core_cls || !g_mid_https) return -1;
    JNIEnv* env = nullptr;
    bool attached = false;
    if (g_jvm->GetEnv((void**)&env, JNI_VERSION_1_6) != JNI_OK) {
        if (g_jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return -2;
        attached = true;
    }

    jstring jMethod = env->NewStringUTF(method ? method : "GET");
    jstring jUrl = env->NewStringUTF(url ? url : "");
    jstring jHdrs = env->NewStringUTF(headers_json ? headers_json : "{}");
    jbyteArray jBody = nullptr;
    if (body_ptr && body_len > 0) {
        jBody = env->NewByteArray((jsize)body_len);
        env->SetByteArrayRegion(jBody, 0, (jsize)body_len, (const jbyte*)body_ptr);
    }
    auto* cb_wrap = (ChunkBridge*)malloc(sizeof(ChunkBridge));
    cb_wrap->ctx = stream_ctx;
    cb_wrap->cb = chunk_cb;

    jintArray jStatusArr = env->NewIntArray(1);
    auto jRes = (jbyteArray)env->CallStaticObjectMethod(
        g_native_core_cls, g_mid_https,
        jMethod, jUrl, jHdrs, jBody,
        (jlong)(intptr_t)cb_wrap, jStatusArr
    );

    jint st = 0;
    env->GetIntArrayRegion(jStatusArr, 0, 1, &st);
    *out_status = (int)st;

    if (jRes) {
        jsize rlen = env->GetArrayLength(jRes);
        if (rlen > 0) {
            uint8_t* copy = (uint8_t*)malloc((size_t)rlen);
            env->GetByteArrayRegion(jRes, 0, rlen, (jbyte*)copy);
            *out_buf = copy;
            *out_len = (size_t)rlen;
        }
        env->DeleteLocalRef(jRes);
    }

    free(cb_wrap);
    if (jBody) env->DeleteLocalRef(jBody);
    env->DeleteLocalRef(jStatusArr);
    env->DeleteLocalRef(jMethod);
    env->DeleteLocalRef(jUrl);
    env->DeleteLocalRef(jHdrs);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) g_jvm->DetachCurrentThread();
    return 0;
}

extern "C" {

JNIEXPORT void JNICALL Java_com_dsh_native_1_shell_NativeCore_nativeSetLibDir(
    JNIEnv* env, jclass, jstring jDir
) {
    if (!jDir) return;
    const char* dir = env->GetStringUTFChars(jDir, nullptr);
    if (dir) {
        dsh_set_native_lib_dir(dir);
        char bash_path[1200];
        snprintf(bash_path, sizeof(bash_path), "%s/libbash.so", dir);
        dsh_sys_init(bash_path, 2);
        env->ReleaseStringUTFChars(jDir, dir);
    }
}

JNIEXPORT jint JNICALL Java_com_dsh_native_1_shell_NativeCore_nativeServerStart(
    JNIEnv* env, jclass cls, jstring jHost, jint port, jstring jWorkspace, jstring jDataDir
) {
    if (!g_jvm) env->GetJavaVM(&g_jvm);
    if (!g_native_core_cls) {
        g_native_core_cls = (jclass)env->NewGlobalRef(cls);
        g_mid_https = env->GetStaticMethodID(
            g_native_core_cls,
            "jniHttpsRequest",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[BJ[I)[B"
        );
        if (g_mid_https) dsh_register_java_http_fn(jni_http_trampoline);
        if (env->ExceptionCheck()) env->ExceptionClear();
    }

    const char* host = jHost ? env->GetStringUTFChars(jHost, nullptr) : "127.0.0.1";
    const char* ws = jWorkspace ? env->GetStringUTFChars(jWorkspace, nullptr) : "/data/local/tmp";
    const char* dd = jDataDir ? env->GetStringUTFChars(jDataDir, nullptr) : "/data/local/tmp";
    int p = dsh_server_start(host, (uint16_t)port, ws, dd, "");
    if (jHost) env->ReleaseStringUTFChars(jHost, host);
    if (jWorkspace) env->ReleaseStringUTFChars(jWorkspace, ws);
    if (jDataDir) env->ReleaseStringUTFChars(jDataDir, dd);
    return p;
}

JNIEXPORT jint JNICALL Java_com_dsh_native_1_shell_NativeCore_nativeServerPort(JNIEnv*, jclass) {
    return dsh_server_port();
}

JNIEXPORT void JNICALL Java_com_dsh_native_1_shell_NativeCore_nativeServerStop(JNIEnv*, jclass) {
    dsh_server_stop();
}

JNIEXPORT void JNICALL Java_com_dsh_native_1_shell_NativeCore_nativeOnHttpChunk(
    JNIEnv* env, jclass, jlong handle, jbyteArray chunk, jint len
) {
    if (!handle || !chunk || len <= 0) return;
    auto* wrap = (ChunkBridge*)(intptr_t)handle;
    if (!wrap->cb) return;
    jbyte* ptr = env->GetByteArrayElements(chunk, nullptr);
    if (ptr) {
        wrap->cb(wrap->ctx, (const uint8_t*)ptr, (size_t)len);
        env->ReleaseByteArrayElements(chunk, ptr, JNI_ABORT);
    }
}

JNIEXPORT jstring JNICALL Java_com_dsh_native_1_shell_NativeCore_nativeCowBegin(
    JNIEnv* env, jclass, jstring jWs, jstring jWid, jint parent
) {
    const char* ws = env->GetStringUTFChars(jWs, nullptr);
    const char* wid = env->GetStringUTFChars(jWid, nullptr);
    char buf[8192] = "";
    cow_world_begin(ws, wid, (int)parent, nullptr, buf, sizeof(buf));
    env->ReleaseStringUTFChars(jWs, ws);
    env->ReleaseStringUTFChars(jWid, wid);
    return env->NewStringUTF(buf);
}

JNIEXPORT jstring JNICALL Java_com_dsh_native_1_shell_NativeCore_nativeCowSpeculate(
    JNIEnv* env, jclass, jstring jWs, jobjectArray jBranches, jstring jVerify
) {
    const char* ws = env->GetStringUTFChars(jWs, nullptr);
    const char* ver = env->GetStringUTFChars(jVerify, nullptr);
    jsize n = env->GetArrayLength(jBranches);
    if (n > 4) n = 4;
    const char* cmds[4]{};
    jstring jstrs[4]{};
    for (jsize i = 0; i < n; ++i) {
        jstrs[i] = (jstring)env->GetObjectArrayElement(jBranches, i);
        cmds[i] = env->GetStringUTFChars(jstrs[i], nullptr);
    }
    char out[32768] = "";
    cow_speculate_parallel(ws, cmds, (int)n, ver, 15000, out, sizeof(out));
    for (jsize i = 0; i < n; ++i) {
        env->ReleaseStringUTFChars(jstrs[i], cmds[i]);
        env->DeleteLocalRef(jstrs[i]);
    }
    env->ReleaseStringUTFChars(jWs, ws);
    env->ReleaseStringUTFChars(jVerify, ver);
    return env->NewStringUTF(out);
}

}
