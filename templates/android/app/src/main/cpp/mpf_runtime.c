/*
 * MPF runtime — JNI bridge into LuaJIT (Step 1).
 *
 * Contract with the host: runLua(source) executes a Lua chunk and returns
 * the string the chunk returns. Lua `print` is routed to logcat (tag MPF).
 *
 * This file is the seed of the real runtime: the UI reconciler, package
 * hooks (@mpf/dev-client plugs in here), and the FFI-based native module
 * loader all attach to this same JNI/Lua boundary.
 */
#include <jni.h>
#include <android/log.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "lua.h"
#include "lauxlib.h"
#include "lualib.h"

#define TAG "MPF"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

/* Lua 5.1-compatible tostring (luaL_tolstring is 5.2+). */
static const char *mpf_tostring(lua_State *L, int idx) {
    const char *s = lua_tostring(L, idx);
    return s ? s : "(value)";
}

/* print(...) -> logcat, so Lua output is visible via `adb logcat`. */
static int mpf_print(lua_State *L) {
    int n = lua_gettop(L);
    size_t len = 0;
    int i;
    for (i = 1; i <= n; i++) {
        const char *s = mpf_tostring(L, i);
        len += strlen(s) + 1;
        lua_pop(L, 1);
    }
    char *buf = (char *)malloc(len + 1);
    if (!buf) return 0;
    buf[0] = '\0';
    for (i = 1; i <= n; i++) {
        const char *s = mpf_tostring(L, i);
        strcat(buf, s);
        if (i < n) strcat(buf, "\t");
        lua_pop(L, 1);
    }
    LOGI("%s", buf);
    free(buf);
    return 0;
}

/* Run source in a fresh LuaJIT state. When bundle_dir is non-NULL it is
 * prepended to package.path so `require("a.b")` resolves to
 * <bundle_dir>/a/b.lua (used by the dev-client hot-reload path).
 * Returns a malloc'd string: the chunk's return value, or
 * "MPF: error: ..." on failure. */
static char *mpf_run_source(const char *source, const char *bundle_dir) {
    lua_State *L = luaL_newstate();
    if (!L) return strdup("MPF: error: could not create LuaJIT state");

    luaL_openlibs(L);
    lua_pushcfunction(L, mpf_print);
    lua_setglobal(L, "print");

    if (bundle_dir) {
        lua_getglobal(L, "package");
        if (lua_istable(L, -1)) {
            lua_getfield(L, -1, "path");
            const char *old = lua_tostring(L, -1);
            char *path = (char *)malloc(strlen(bundle_dir) + strlen(old ? old : "") + 8);
            sprintf(path, "%s/?.lua;%s", bundle_dir, old ? old : "");
            lua_pop(L, 1);
            lua_pushstring(L, path);
            lua_setfield(L, -2, "path");
            free(path);
        }
        lua_pop(L, 1);
    }

    int status = luaL_loadstring(L, source);
    if (status == 0) {
        status = lua_pcall(L, 0, 1, 0);
    }

    char *result;
    if (status == 0) {
        const char *s = lua_tostring(L, -1);
        result = strdup(s ? s : "");
    } else {
        const char *err = lua_tostring(L, -1);
        const char *prefix = "MPF: Lua error: ";
        result = (char *)malloc(strlen(prefix) + strlen(err ? err : "?") + 1);
        strcpy(result, prefix);
        strcat(result, err ? err : "?");
        LOGE("%s", result);
    }
    lua_close(L);
    return result;
}

JNIEXPORT jstring JNICALL
Java_dev_mpf_host_NativeBridge_runLua(JNIEnv *env, jobject thiz, jstring source) {
    (void)thiz;
    const char *src = (*env)->GetStringUTFChars(env, source, NULL);
    if (!src) return (*env)->NewStringUTF(env, "MPF: error: bad input string");

    char *result = mpf_run_source(src, NULL);
    (*env)->ReleaseStringUTFChars(env, source, src);

    jstring out = (*env)->NewStringUTF(env, result ? result : "");
    free(result);
    return out;
}

/* Read a whole file; returns malloc'd buffer or NULL. */
static char *read_file(const char *path) {
    FILE *f = fopen(path, "rb");
    if (!f) return NULL;
    fseek(f, 0, SEEK_END);
    long size = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (size < 0) { fclose(f); return NULL; }
    char *buf = (char *)malloc(size + 1);
    if (!buf) { fclose(f); return NULL; }
    size_t read = fread(buf, 1, size, f);
    buf[read] = '\0';
    fclose(f);
    return buf;
}

JNIEXPORT jstring JNICALL
Java_dev_mpf_host_NativeBridge_runLuaFile(JNIEnv *env, jobject thiz, jstring path) {
    (void)thiz;
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    if (!p) return (*env)->NewStringUTF(env, "MPF: error: bad path string");

    char *source = read_file(p);
    char *result;
    if (!source) {
        result = (char *)malloc(strlen(p) + 32);
        sprintf(result, "MPF: error: cannot read %s", p);
    } else {
        /* bundle dir = dirname(path), for require() resolution */
        char *dir = strdup(p);
        char *slash = strrchr(dir, '/');
        if (slash) *slash = '\0'; else strcpy(dir, ".");
        result = mpf_run_source(source, dir);
        free(dir);
        free(source);
    }
    (*env)->ReleaseStringUTFChars(env, path, p);

    jstring out = (*env)->NewStringUTF(env, result ? result : "");
    free(result);
    return out;
}
