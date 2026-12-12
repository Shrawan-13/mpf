/*
 * MPF runtime — JNI bridge between Kotlin host views and LuaJIT.
 *
 * One persistent LuaJIT state (created on initHost) lives for the life of
 * the process: UI hooks/state survive hot reloads because the Lua-side
 * reconciler (mpf.ui) stays loaded and re-renders.
 *
 * Lua -> Kotlin: the MPF_HOST table registered here. Each function calls
 * the matching method on the Kotlin UiHost object (dev.mpf.host.UiHost).
 * Kotlin -> Lua: nativeEvent (view events) and nativeFrame (Choreographer
 * ticks) look up globals maintained by mpf.ui:
 *   __MPF_EVENT_HANDLERS["<viewId>:<event>"] = fn(payload)
 *   __mpf_frame_tick(nowMs)
 *
 * Threading: everything runs on the Android UI thread (Kotlin calls into
 * JNI from the UI thread; events/frames are delivered there too), so a
 * single cached JNIEnv* is safe.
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

/* ---------------- Kotlin UiHost method cache ---------------- */

static JavaVM *g_vm = NULL;
static jobject g_host = NULL; /* global ref */
static JNIEnv *g_env = NULL;  /* current UI-thread env, set per JNI entry */

static jmethodID m_createView = NULL;
static jmethodID m_setPropString = NULL;
static jmethodID m_setPropNumber = NULL;
static jmethodID m_setPropBool = NULL;
static jmethodID m_removeProp = NULL;
static jmethodID m_setHandler = NULL;
static jmethodID m_appendChild = NULL;
static jmethodID m_removeChild = NULL;
static jmethodID m_destroyView = NULL;
static jmethodID m_applyLayout = NULL;
static jmethodID m_requestFrame = NULL;
static jmethodID m_logPrint = NULL; /* optional: UiHost.logPrint(level,tag,msg) */

/* Forward a log line to the Kotlin host (dev server sees it in dev builds). */
static void host_log(const char *level, const char *tag, const char *msg) {
    JNIEnv *env = g_env;
    if (!env || !g_host || !m_logPrint) return;
    jstring jl = (*env)->NewStringUTF(env, level);
    jstring jt = (*env)->NewStringUTF(env, tag);
    jstring jm = (*env)->NewStringUTF(env, msg);
    (*env)->CallVoidMethod(env, g_host, m_logPrint, jl, jt, jm);
    (*env)->DeleteLocalRef(env, jl);
    (*env)->DeleteLocalRef(env, jt);
    (*env)->DeleteLocalRef(env, jm);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

static void clear_java_exception(lua_State *L, const char *where) {
    JNIEnv *env = g_env;
    if (!env || !(*env)->ExceptionCheck(env)) return;
    jobject ex = (*env)->ExceptionOccurred(env);
    (*env)->ExceptionDescribe(env); /* full stack to logcat */
    (*env)->ExceptionClear(env);
    char msg[1024];
    msg[0] = '\0';
    if (ex) {
        jclass tc = (*env)->FindClass(env, "java/lang/Throwable");
        jmethodID ts = tc ? (*env)->GetMethodID(env, tc, "toString", "()Ljava/lang/String;") : NULL;
        if (ts) {
            jstring js = (jstring)(*env)->CallObjectMethod(env, ex, ts);
            if (js) {
                const char *s = (*env)->GetStringUTFChars(env, js, NULL);
                if (s) {
                    snprintf(msg, sizeof(msg), "Java exception in %s: %s", where, s);
                    (*env)->ReleaseStringUTFChars(env, js, s);
                }
                (*env)->DeleteLocalRef(env, js);
            }
        }
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, ex);
    }
    if (msg[0] == '\0') {
        snprintf(msg, sizeof(msg), "Java exception in %s", where);
    }
    LOGE("%s", msg);
    host_log("error", "java", msg);
    if (L) luaL_error(L, "%s", msg);
}

/* ---------------- Lua <-> host bridge ---------------- */

static int host_create_view(lua_State *L) {
    const char *type = luaL_checkstring(L, 1);
    JNIEnv *env = g_env;
    if (!env || !g_host) { lua_pushinteger(L, -1); return 1; }
    jstring jt = (*env)->NewStringUTF(env, type);
    jint id = (*env)->CallIntMethod(env, g_host, m_createView, jt);
    (*env)->DeleteLocalRef(env, jt);
    clear_java_exception(L, "createView");
    lua_pushinteger(L, id);
    return 1;
}

static int host_set_prop(lua_State *L) {
    jint id = (jint)luaL_checkinteger(L, 1);
    const char *key = luaL_checkstring(L, 2);
    JNIEnv *env = g_env;
    if (!env || !g_host) return 0;
    jstring jk = (*env)->NewStringUTF(env, key);
    int t = lua_type(L, 3);
    if (t == LUA_TSTRING) {
        jstring jv = (*env)->NewStringUTF(env, lua_tostring(L, 3));
        (*env)->CallVoidMethod(env, g_host, m_setPropString, id, jk, jv);
        (*env)->DeleteLocalRef(env, jv);
    } else if (t == LUA_TNUMBER) {
        (*env)->CallVoidMethod(env, g_host, m_setPropNumber, id, jk, (jdouble)lua_tonumber(L, 3));
    } else if (t == LUA_TBOOLEAN) {
        (*env)->CallVoidMethod(env, g_host, m_setPropBool, id, jk, (jboolean)lua_toboolean(L, 3));
    } else if (t == LUA_TNIL) {
        (*env)->CallVoidMethod(env, g_host, m_removeProp, id, jk);
    }
    (*env)->DeleteLocalRef(env, jk);
    clear_java_exception(L, "setProp");
    return 0;
}

static int host_set_handler(lua_State *L) {
    jint id = (jint)luaL_checkinteger(L, 1);
    const char *event = luaL_checkstring(L, 2);
    JNIEnv *env = g_env;
    if (!env || !g_host) return 0;
    jstring je = (*env)->NewStringUTF(env, event);
    (*env)->CallVoidMethod(env, g_host, m_setHandler, id, je);
    (*env)->DeleteLocalRef(env, je);
    clear_java_exception(L, "setHandler");
    return 0;
}

static int host_append_child(lua_State *L) {
    JNIEnv *env = g_env;
    if (!env || !g_host) return 0;
    (*env)->CallVoidMethod(env, g_host, m_appendChild,
        (jint)luaL_checkinteger(L, 1), (jint)luaL_checkinteger(L, 2));
    clear_java_exception(L, "appendChild");
    return 0;
}

static int host_remove_child(lua_State *L) {
    JNIEnv *env = g_env;
    if (!env || !g_host) return 0;
    (*env)->CallVoidMethod(env, g_host, m_removeChild,
        (jint)luaL_checkinteger(L, 1), (jint)luaL_checkinteger(L, 2));
    clear_java_exception(L, "removeChild");
    return 0;
}

static int host_destroy_view(lua_State *L) {
    JNIEnv *env = g_env;
    if (!env || !g_host) return 0;
    (*env)->CallVoidMethod(env, g_host, m_destroyView, (jint)luaL_checkinteger(L, 1));
    clear_java_exception(L, "destroyView");
    return 0;
}

static int host_apply_layout(lua_State *L) {
    JNIEnv *env = g_env;
    if (!env || !g_host) return 0;
    (*env)->CallVoidMethod(env, g_host, m_applyLayout, (jint)luaL_checkinteger(L, 1));
    clear_java_exception(L, "applyLayout");
    return 0;
}

static int host_request_frame(lua_State *L) {
    JNIEnv *env = g_env;
    if (!env || !g_host) return 0;
    (*env)->CallVoidMethod(env, g_host, m_requestFrame);
    clear_java_exception(L, "requestFrame");
    return 0;
}

/* ---------------- Lua state ---------------- */

static lua_State *g_L = NULL;

static const char *mpf_tostring(lua_State *L, int idx) {
    const char *s = lua_tostring(L, idx);
    return s ? s : "(value)";
}

static int mpf_print(lua_State *L) {
    int n = lua_gettop(L);
    size_t len = 0;
    int i;
    for (i = 1; i <= n; i++) {
        len += strlen(mpf_tostring(L, i)) + 1;
    }
    char *buf = (char *)malloc(len + 1);
    if (!buf) return 0;
    buf[0] = '\0';
    for (i = 1; i <= n; i++) {
        strcat(buf, mpf_tostring(L, i));
        if (i < n) strcat(buf, "\t");
    }
    LOGI("%s", buf);
    host_log("info", "lua", buf);
    free(buf);
    return 0;
}

static void register_host_table(lua_State *L) {
    static const luaL_Reg funcs[] = {
        { "createView", host_create_view },
        { "setProp", host_set_prop },
        { "setHandler", host_set_handler },
        { "appendChild", host_append_child },
        { "removeChild", host_remove_child },
        { "destroyView", host_destroy_view },
        { "applyLayout", host_apply_layout },
        { "requestFrame", host_request_frame },
        { NULL, NULL }
    };
    lua_newtable(L);
    luaL_register(L, NULL, funcs);
    lua_setglobal(L, "MPF_HOST");
}

static lua_State *ensure_state(JNIEnv *env) {
    if (g_L) return g_L;
    g_env = env;
    g_L = luaL_newstate();
    if (!g_L) return NULL;
    luaL_openlibs(g_L);
    lua_pushcfunction(g_L, mpf_print);
    lua_setglobal(g_L, "print");
    register_host_table(g_L);
    LOGI("LuaJIT state created");
    return g_L;
}

static char *run_source(lua_State *L, const char *source, const char *bundle_dir) {
    if (bundle_dir) {
        /* prepend "<bundle_dir>/?.lua;" to package.path (idempotent) */
        lua_getglobal(L, "package");
        if (lua_istable(L, -1)) {
            lua_getfield(L, -1, "path");
            const char *old = lua_tostring(L, -1);
            char *prefix = (char *)malloc(strlen(bundle_dir) + 8);
            sprintf(prefix, "%s/?.lua;", bundle_dir);
            if (!old || strncmp(old, prefix, strlen(prefix)) != 0) {
                char *path = (char *)malloc(strlen(prefix) + strlen(old ? old : "") + 1);
                sprintf(path, "%s%s", prefix, old ? old : "");
                lua_pop(L, 1); /* old path */
                lua_pushstring(L, path);
                lua_setfield(L, -2, "path");
                free(path);
            } else {
                lua_pop(L, 1); /* old path */
            }
            free(prefix);
        }
        lua_pop(L, 1); /* package */
    }

    int status = luaL_loadstring(L, source);
    if (status == 0) status = lua_pcall(L, 0, 1, 0);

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
    lua_pop(L, 1);
    return result;
}

static char *read_file(const char *path) {
    FILE *f = fopen(path, "rb");
    if (!f) return NULL;
    fseek(f, 0, SEEK_END);
    long size = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (size < 0) { fclose(f); return NULL; }
    char *buf = (char *)malloc(size + 1);
    if (!buf) { fclose(f); return NULL; }
    size_t n = fread(buf, 1, size, f);
    buf[n] = '\0';
    fclose(f);
    return buf;
}

/* ---------------- JNI entry points ---------------- */

JNIEXPORT void JNICALL
Java_dev_mpf_host_NativeBridge_initHost(JNIEnv *env, jobject thiz, jobject host) {
    (void)thiz;
    g_env = env;
    (*env)->GetJavaVM(env, &g_vm);
    if (g_host) {
        (*env)->DeleteGlobalRef(env, g_host);
        g_host = NULL;
    }
    g_host = (*env)->NewGlobalRef(env, host);
    jclass cls = (*env)->GetObjectClass(env, host);
#define GET_MID(field, name, sig) \
    field = (*env)->GetMethodID(env, cls, name, sig)
    GET_MID(m_createView, "createView", "(Ljava/lang/String;)I");
    GET_MID(m_setPropString, "setPropString", "(ILjava/lang/String;Ljava/lang/String;)V");
    GET_MID(m_setPropNumber, "setPropNumber", "(ILjava/lang/String;D)V");
    GET_MID(m_setPropBool, "setPropBool", "(ILjava/lang/String;Z)V");
    GET_MID(m_removeProp, "removeProp", "(ILjava/lang/String;)V");
    GET_MID(m_setHandler, "setHandler", "(ILjava/lang/String;)V");
    GET_MID(m_appendChild, "appendChild", "(II)V");
    GET_MID(m_removeChild, "removeChild", "(II)V");
    GET_MID(m_destroyView, "destroyView", "(I)V");
    GET_MID(m_applyLayout, "applyLayout", "(I)V");
    GET_MID(m_requestFrame, "requestFrame", "()V");
    GET_MID(m_logPrint, "logPrint", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
#undef GET_MID
    (*env)->DeleteLocalRef(env, cls);
    ensure_state(env);
    if (env && (*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
}

JNIEXPORT jstring JNICALL
Java_dev_mpf_host_NativeBridge_runLua(JNIEnv *env, jobject thiz, jstring source) {
    (void)thiz;
    g_env = env;
    lua_State *L = ensure_state(env);
    if (!L) return (*env)->NewStringUTF(env, "MPF: error: could not create LuaJIT state");
    const char *src = (*env)->GetStringUTFChars(env, source, NULL);
    if (!src) return (*env)->NewStringUTF(env, "MPF: error: bad input string");
    char *result = run_source(L, src, NULL);
    (*env)->ReleaseStringUTFChars(env, source, src);
    jstring out = (*env)->NewStringUTF(env, result ? result : "");
    free(result);
    return out;
}

JNIEXPORT jstring JNICALL
Java_dev_mpf_host_NativeBridge_runLuaFile(JNIEnv *env, jobject thiz, jstring path) {
    (void)thiz;
    g_env = env;
    lua_State *L = ensure_state(env);
    if (!L) return (*env)->NewStringUTF(env, "MPF: error: could not create LuaJIT state");
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    if (!p) return (*env)->NewStringUTF(env, "MPF: error: bad path string");

    char *source = read_file(p);
    char *result;
    if (!source) {
        result = (char *)malloc(strlen(p) + 32);
        sprintf(result, "MPF: error: cannot read %s", p);
    } else {
        char *dir = strdup(p);
        char *slash = strrchr(dir, '/');
        if (slash) *slash = '\0'; else strcpy(dir, ".");
        result = run_source(L, source, dir);
        free(dir);
        free(source);
    }
    (*env)->ReleaseStringUTFChars(env, path, p);
    jstring out = (*env)->NewStringUTF(env, result ? result : "");
    free(result);
    return out;
}

JNIEXPORT void JNICALL
Java_dev_mpf_host_NativeBridge_nativeEvent(
    JNIEnv *env, jobject thiz, jint viewId, jstring event, jstring payload) {
    (void)thiz;
    g_env = env;
    lua_State *L = ensure_state(env);
    if (!L) return;
    const char *ev = (*env)->GetStringUTFChars(env, event, NULL);
    const char *pl = (*env)->GetStringUTFChars(env, payload, NULL);
    if (!ev) return;

    char key[64];
    snprintf(key, sizeof(key), "%d:%s", (int)viewId, ev);

    lua_getglobal(L, "__MPF_EVENT_HANDLERS");
    if (lua_istable(L, -1)) {
        lua_getfield(L, -1, key);
        if (lua_isfunction(L, -1)) {
            lua_pushstring(L, pl ? pl : "");
            if (lua_pcall(L, 1, 0, 0) != 0) {
                LOGE("event handler %s error: %s", key, lua_tostring(L, -1));
                lua_pop(L, 1);
            }
        } else {
            lua_pop(L, 1);
        }
    }
    lua_pop(L, 1); /* handlers table */
    (*env)->ReleaseStringUTFChars(env, event, ev);
    if (pl) (*env)->ReleaseStringUTFChars(env, payload, pl);
}

JNIEXPORT void JNICALL
Java_dev_mpf_host_NativeBridge_nativeFrame(JNIEnv *env, jobject thiz, jdouble nowMs) {
    (void)thiz;
    g_env = env;
    lua_State *L = ensure_state(env);
    if (!L) return;
    lua_getglobal(L, "__mpf_frame_tick");
    if (lua_isfunction(L, -1)) {
        lua_pushnumber(L, (lua_Number)nowMs);
        if (lua_pcall(L, 1, 0, 0) != 0) {
            LOGE("frame tick error: %s", lua_tostring(L, -1));
            lua_pop(L, 1);
        }
    } else {
        lua_pop(L, 1);
    }
}
