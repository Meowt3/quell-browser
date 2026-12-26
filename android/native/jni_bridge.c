#include <jni.h>
#include <stddef.h>
#include <stdint.h>

extern void* quell_core_open(const char* db_path);
extern char* quell_core_dispatch(void* handle, const char* cmd_json);
extern void quell_string_free(char* ptr);
extern void quell_core_close(void* handle);

JNIEXPORT jlong JNICALL
Java_org_quell_browser_core_NativeCore_nativeOpen(JNIEnv* env, jclass clazz, jstring dbPath) {
    (void)clazz;
    if (dbPath == NULL) return 0;
    const char* path = (*env)->GetStringUTFChars(env, dbPath, NULL);
    if (path == NULL) return 0;
    void* handle = quell_core_open(path);
    (*env)->ReleaseStringUTFChars(env, dbPath, path);
    return (jlong)(uintptr_t)handle;
}

JNIEXPORT jstring JNICALL
Java_org_quell_browser_core_NativeCore_nativeDispatch(
    JNIEnv* env, jclass clazz, jlong handle, jstring cmdJson
) {
    (void)clazz;
    if (handle == 0 || cmdJson == NULL) {
        return (*env)->NewStringUTF(env, "{\"ok\":false,\"error\":\"invalid_handle\"}");
    }
    const char* cmd = (*env)->GetStringUTFChars(env, cmdJson, NULL);
    if (cmd == NULL) {
        return (*env)->NewStringUTF(env, "{\"ok\":false,\"error\":\"oom\"}");
    }
    char* reply = quell_core_dispatch((void*)(uintptr_t)handle, cmd);
    (*env)->ReleaseStringUTFChars(env, cmdJson, cmd);
    if (reply == NULL) {
        return (*env)->NewStringUTF(env, "{\"ok\":false,\"error\":\"null_reply\"}");
    }
    jstring out = (*env)->NewStringUTF(env, reply);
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
