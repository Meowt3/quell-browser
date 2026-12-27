#include <jni.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

extern void* quell_core_open(const char* db_path);
extern char* quell_core_dispatch(void* handle, const char* cmd_json);
extern void quell_string_free(char* ptr);
extern void quell_core_close(void* handle);

static char* copy_jbytes_to_cstr(JNIEnv* env, jbyteArray arr) {
    if (arr == NULL) return NULL;
    jsize len = (*env)->GetArrayLength(env, arr);
    if (len < 0) return NULL;
    char* buf = (char*)malloc((size_t)len + 1);
    if (buf == NULL) return NULL;
    if (len > 0) {
        (*env)->GetByteArrayRegion(env, arr, 0, len, (jbyte*)buf);
    }
    buf[len] = '\0';
    return buf;
}

static jbyteArray cstr_to_jbytes(JNIEnv* env, const char* s) {
    size_t len = s ? strlen(s) : 0;
    if (len > (size_t)INT32_MAX) {
        return NULL;
    }
    jbyteArray out = (*env)->NewByteArray(env, (jsize)len);
    if (out != NULL && len > 0) {
        (*env)->SetByteArrayRegion(env, out, 0, (jsize)len, (const jbyte*)s);
    }
    return out;
}

JNIEXPORT jlong JNICALL
Java_org_quell_browser_core_NativeCore_nativeOpen(JNIEnv* env, jclass clazz, jbyteArray dbPathUtf8) {
    (void)clazz;
    char* path = copy_jbytes_to_cstr(env, dbPathUtf8);
    if (path == NULL) return 0;
    void* handle = quell_core_open(path);
    free(path);
    return (jlong)(uintptr_t)handle;
}

JNIEXPORT jbyteArray JNICALL
Java_org_quell_browser_core_NativeCore_nativeDispatch(
    JNIEnv* env, jclass clazz, jlong handle, jbyteArray cmdJsonUtf8
) {
    (void)clazz;
    if (handle == 0 || cmdJsonUtf8 == NULL) {
        return cstr_to_jbytes(env, "{\"ok\":false,\"error\":\"invalid_handle\"}");
    }
    char* cmd = copy_jbytes_to_cstr(env, cmdJsonUtf8);
    if (cmd == NULL) {
        return cstr_to_jbytes(env, "{\"ok\":false,\"error\":\"oom\"}");
    }
    char* reply = quell_core_dispatch((void*)(uintptr_t)handle, cmd);
    free(cmd);
    if (reply == NULL) {
        return cstr_to_jbytes(env, "{\"ok\":false,\"error\":\"null_reply\"}");
    }
    jbyteArray out = cstr_to_jbytes(env, reply);
    quell_string_free(reply);
    return out;
}

JNIEXPORT void JNICALL
Java_org_quell_browser_core_NativeCore_nativeClose(JNIEnv* env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    if (handle != 0) {
        quell_core_close((void*)(uintptr_t)handle);
    }
}
