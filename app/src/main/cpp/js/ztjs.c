/*
 * JNI glue between the JS engine service (plugins/data/js/JsEngineService.kt, run in an
 * isolated process) and QuickJS-ng. tools/upstream.py compiles it together with the pinned
 * QuickJS-ng sources into libztjs.so.
 *
 * One engine is one runtime and one context for one plugin script. The context gets the
 * language's own objects and nothing that reaches files, the network or other processes:
 * quickjs-libc (std, os) is not compiled in. What a script can call on the host is the
 * `zt` object below (log, decode, encode) plus console.log as a familiar alias of zt.log.
 *
 * Each call has a deadline that the interrupt handler enforces, and each runtime a memory
 * and stack limit, so a looping or greedy script ends its own call, not the terminal.
 */
#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "quickjs.h"

#define MAX_LOG_LINES 32
#define MAX_LOG_BYTES 1024

typedef struct {
    JSRuntime *rt;
    JSContext *ctx;
    JSValue intercept;
    int64_t deadline_ns;
    int timed_out;
    int log_count;
    char *logs[MAX_LOG_LINES];
} Engine;

static int64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static int interrupt_handler(JSContext *ctx, void *opaque) {
    Engine *engine = opaque;
    if (now_ns() > engine->deadline_ns) {
        engine->timed_out = 1;
        return 1;
    }
    return 0;
}

static void clear_logs(Engine *engine) {
    for (int i = 0; i < engine->log_count; i++) free(engine->logs[i]);
    engine->log_count = 0;
}

/* zt.log(...values): one line per call, values joined by spaces; lines past the cap are dropped. */
static JSValue js_log(JSContext *ctx, JSValueConst this_val, int argc, JSValueConst *argv) {
    Engine *engine = JS_GetContextOpaque(ctx);
    if (engine->log_count >= MAX_LOG_LINES) return JS_UNDEFINED;
    char *line = malloc(MAX_LOG_BYTES + 1);
    if (!line) return JS_UNDEFINED;
    size_t used = 0;
    for (int i = 0; i < argc && used < MAX_LOG_BYTES; i++) {
        size_t len;
        const char *text = JS_ToCStringLen(ctx, &len, argv[i]);
        if (!text) {
            JS_FreeValue(ctx, JS_GetException(ctx));
            text = JS_ToCStringLen(ctx, &len, JS_NULL);
            if (!text) break;
        }
        if (i > 0 && used < MAX_LOG_BYTES) line[used++] = ' ';
        size_t take = len < MAX_LOG_BYTES - used ? len : MAX_LOG_BYTES - used;
        memcpy(line + used, text, take);
        used += take;
        JS_FreeCString(ctx, text);
    }
    line[used] = '\0';
    engine->logs[engine->log_count++] = line;
    return JS_UNDEFINED;
}

/* zt.decode(bytes): the UTF-8 text of a Uint8Array. */
static JSValue js_decode(JSContext *ctx, JSValueConst this_val, int argc, JSValueConst *argv) {
    size_t size;
    uint8_t *data = JS_GetUint8Array(ctx, &size, argc > 0 ? argv[0] : JS_UNDEFINED);
    if (!data) return JS_EXCEPTION;
    return JS_NewStringLen(ctx, (const char *)data, size);
}

/* zt.encode(text): the UTF-8 bytes of a string, as a Uint8Array. */
static JSValue js_encode(JSContext *ctx, JSValueConst this_val, int argc, JSValueConst *argv) {
    size_t len;
    const char *text = JS_ToCStringLen(ctx, &len, argc > 0 ? argv[0] : JS_UNDEFINED);
    if (!text) return JS_EXCEPTION;
    JSValue bytes = JS_NewUint8ArrayCopy(ctx, (const uint8_t *)text, len);
    JS_FreeCString(ctx, text);
    return bytes;
}

static void install_host(JSContext *ctx) {
    JSValue global = JS_GetGlobalObject(ctx);
    JSValue zt = JS_NewObject(ctx);
    JS_SetPropertyStr(ctx, zt, "log", JS_NewCFunction(ctx, js_log, "log", 1));
    JS_SetPropertyStr(ctx, zt, "decode", JS_NewCFunction(ctx, js_decode, "decode", 1));
    JS_SetPropertyStr(ctx, zt, "encode", JS_NewCFunction(ctx, js_encode, "encode", 1));
    JS_SetPropertyStr(ctx, global, "zt", zt);
    JSValue console = JS_NewObject(ctx);
    JS_SetPropertyStr(ctx, console, "log", JS_NewCFunction(ctx, js_log, "log", 1));
    JS_SetPropertyStr(ctx, global, "console", console);
    JS_FreeValue(ctx, global);
}

/*
 * Text crosses JNI as UTF-8 bytes, never through NewStringUTF or GetStringUTFChars: those
 * use modified UTF-8, which mangles characters outside the BMP that titles, output and
 * scripts may contain.
 */
static jbyteArray new_bytes(JNIEnv *env, const char *text, size_t len) {
    if (!text) return NULL;
    jbyteArray array = (*env)->NewByteArray(env, (jsize)len);
    if (array) (*env)->SetByteArrayRegion(env, array, 0, (jsize)len, (const jbyte *)text);
    return array;
}

static jbyteArray new_text(JNIEnv *env, const char *text) {
    return text ? new_bytes(env, text, strlen(text)) : NULL;
}

/* The pending exception's message with its stack, as a Java string; clears the exception. */
static jbyteArray exception_text(JNIEnv *env, Engine *engine) {
    JSContext *ctx = engine->ctx;
    JSValue error = JS_GetException(ctx);
    const char *message = JS_ToCString(ctx, error);
    jbyteArray result;
    if (!message) {
        JS_FreeValue(ctx, JS_GetException(ctx));
        result = new_text(env, "the script threw a value that has no text");
    } else {
        JSValue stack = JS_IsError(error) ? JS_GetPropertyStr(ctx, error, "stack") : JS_UNDEFINED;
        const char *trace = JS_IsString(stack) ? JS_ToCString(ctx, stack) : NULL;
        if (trace && trace[0]) {
            size_t size = strlen(message) + strlen(trace) + 2;
            char *joined = malloc(size);
            if (joined) {
                snprintf(joined, size, "%s\n%s", message, trace);
                result = new_text(env, joined);
                free(joined);
            } else {
                result = new_text(env, message);
            }
        } else {
            result = new_text(env, message);
        }
        if (trace) JS_FreeCString(ctx, trace);
        JS_FreeValue(ctx, stack);
        JS_FreeCString(ctx, message);
    }
    JS_FreeValue(ctx, error);
    return result;
}

JNIEXPORT jlong JNICALL
Java_dev_zerotermux_plugins_data_js_JsNative_create(JNIEnv *env, jclass cls, jlong memory_limit, jlong stack_limit) {
    Engine *engine = calloc(1, sizeof(Engine));
    if (!engine) return 0;
    engine->rt = JS_NewRuntime();
    if (!engine->rt) {
        free(engine);
        return 0;
    }
    JS_SetMemoryLimit(engine->rt, (size_t)memory_limit);
    JS_SetMaxStackSize(engine->rt, (size_t)stack_limit);
    JS_SetInterruptHandler(engine->rt, interrupt_handler, engine);
    engine->ctx = JS_NewContext(engine->rt);
    if (!engine->ctx) {
        JS_FreeRuntime(engine->rt);
        free(engine);
        return 0;
    }
    JS_SetContextOpaque(engine->ctx, engine);
    engine->intercept = JS_UNDEFINED;
    install_host(engine->ctx);
    return (jlong)(intptr_t)engine;
}

JNIEXPORT void JNICALL
Java_dev_zerotermux_plugins_data_js_JsNative_destroy(JNIEnv *env, jclass cls, jlong handle) {
    Engine *engine = (Engine *)(intptr_t)handle;
    if (!engine) return;
    clear_logs(engine);
    JS_FreeValue(engine->ctx, engine->intercept);
    JS_FreeContext(engine->ctx);
    JS_FreeRuntime(engine->rt);
    free(engine);
}

static void begin(Engine *engine, jlong deadline_ms) {
    // The service may run calls on another thread than the one that created the runtime.
    JS_UpdateStackTop(engine->rt);
    engine->deadline_ns = now_ns() + (int64_t)deadline_ms * 1000000LL;
    engine->timed_out = 0;
    clear_logs(engine);
}

/*
 * Runs the script's top level, which must leave a global function `intercept`. Returns null
 * when it did, otherwise why not.
 */
JNIEXPORT jbyteArray JNICALL
Java_dev_zerotermux_plugins_data_js_JsNative_load(JNIEnv *env, jclass cls, jlong handle, jbyteArray source, jstring name, jlong deadline_ms) {
    Engine *engine = (Engine *)(intptr_t)handle;
    JSContext *ctx = engine->ctx;
    // JS_Eval wants a terminating NUL after the source.
    jsize code_len = (*env)->GetArrayLength(env, source);
    char *code = malloc((size_t)code_len + 1);
    if (!code) return new_text(env, "out of memory");
    (*env)->GetByteArrayRegion(env, source, 0, code_len, (jbyte *)code);
    code[code_len] = '\0';
    const char *file = (*env)->GetStringUTFChars(env, name, NULL);
    begin(engine, deadline_ms);
    JSValue value = JS_Eval(ctx, code, (size_t)code_len, file, JS_EVAL_TYPE_GLOBAL);
    free(code);
    (*env)->ReleaseStringUTFChars(env, name, file);
    if (JS_IsException(value)) {
        if (engine->timed_out) {
            JS_FreeValue(ctx, JS_GetException(ctx));
            return new_text(env, "the script's top level ran past its time");
        }
        return exception_text(env, engine);
    }
    JS_FreeValue(ctx, value);
    JSValue global = JS_GetGlobalObject(ctx);
    JSValue intercept = JS_GetPropertyStr(ctx, global, "intercept");
    JS_FreeValue(ctx, global);
    if (!JS_IsFunction(ctx, intercept)) {
        JS_FreeValue(ctx, intercept);
        return new_text(env, "the script does not define a global function intercept");
    }
    JS_FreeValue(ctx, engine->intercept);
    engine->intercept = intercept;
    return NULL;
}

/* Reads `bytes` of a returned args object: a Uint8Array, an ArrayBuffer or a string (UTF-8). */
static jbyteArray read_bytes(JNIEnv *env, JSContext *ctx, JSValueConst value) {
    size_t size;
    const uint8_t *data = NULL;
    const char *text = NULL;
    if (JS_IsString(value)) {
        text = JS_ToCStringLen(ctx, &size, value);
        data = (const uint8_t *)text;
    } else if (JS_IsArrayBuffer(value)) {
        data = JS_GetArrayBuffer(ctx, &size, value);
    } else if (JS_GetTypedArrayType(value) >= 0) {
        data = JS_GetUint8Array(ctx, &size, value);
    }
    if (!data) {
        JS_FreeValue(ctx, JS_GetException(ctx));
        return NULL;
    }
    jbyteArray array = new_bytes(env, (const char *)data, size);
    if (text) JS_FreeCString(ctx, text);
    return array;
}

static jobjectArray answer(JNIEnv *env, Engine *engine, const char *status, jbyteArray outcome, jbyteArray bytes, jbyteArray text) {
    jclass object_class = (*env)->FindClass(env, "java/lang/Object");
    jclass bytes_class = (*env)->FindClass(env, "[B");
    jobjectArray logs = (*env)->NewObjectArray(env, engine->log_count, bytes_class, NULL);
    for (int i = 0; i < engine->log_count; i++) {
        jbyteArray line = new_text(env, engine->logs[i]);
        (*env)->SetObjectArrayElement(env, logs, i, line);
        (*env)->DeleteLocalRef(env, line);
    }
    clear_logs(engine);
    jobjectArray result = (*env)->NewObjectArray(env, 5, object_class, NULL);
    jstring word = (*env)->NewStringUTF(env, status); // ASCII
    (*env)->SetObjectArrayElement(env, result, 0, word);
    (*env)->SetObjectArrayElement(env, result, 1, outcome);
    (*env)->SetObjectArrayElement(env, result, 2, bytes);
    (*env)->SetObjectArrayElement(env, result, 3, text);
    (*env)->SetObjectArrayElement(env, result, 4, logs);
    return result;
}

static jbyteArray string_property(JNIEnv *env, JSContext *ctx, JSValueConst obj, const char *key) {
    JSValue value = JS_GetPropertyStr(ctx, obj, key);
    jbyteArray result = NULL;
    if (JS_IsString(value)) {
        size_t len;
        const char *text = JS_ToCStringLen(ctx, &len, value);
        if (text) {
            result = new_bytes(env, text, len);
            JS_FreeCString(ctx, text);
        }
    }
    JS_FreeValue(ctx, value);
    return result;
}

/*
 * Calls intercept(call) with [call_json] parsed and its args.bytes set to [bytes]. Answers
 * [status, outcome, bytes, reason or error, logs]: status "ok" with the returned outcome
 * word, args.bytes when given, and the cancel reason; "error" with why; "timeout".
 */
JNIEXPORT jobjectArray JNICALL
Java_dev_zerotermux_plugins_data_js_JsNative_invoke(JNIEnv *env, jclass cls, jlong handle, jbyteArray call_json, jbyteArray bytes, jlong deadline_ms) {
    Engine *engine = (Engine *)(intptr_t)handle;
    JSContext *ctx = engine->ctx;
    begin(engine, deadline_ms);
    jsize json_len = (*env)->GetArrayLength(env, call_json);
    char *json = malloc((size_t)json_len + 1);
    if (!json) return answer(env, engine, "error", NULL, NULL, new_text(env, "out of memory"));
    (*env)->GetByteArrayRegion(env, call_json, 0, json_len, (jbyte *)json);
    json[json_len] = '\0';
    JSValue call = JS_ParseJSON(ctx, json, (size_t)json_len, "<call>");
    free(json);
    if (JS_IsException(call)) return answer(env, engine, "error", NULL, NULL, exception_text(env, engine));
    JSValue args = JS_GetPropertyStr(ctx, call, "args");
    jsize size = (*env)->GetArrayLength(env, bytes);
    jbyte *data = (*env)->GetByteArrayElements(env, bytes, NULL);
    JS_SetPropertyStr(ctx, args, "bytes", JS_NewUint8ArrayCopy(ctx, (const uint8_t *)data, (size_t)size));
    (*env)->ReleaseByteArrayElements(env, bytes, data, JNI_ABORT);
    JS_FreeValue(ctx, args);

    JSValue returned = JS_Call(ctx, engine->intercept, JS_UNDEFINED, 1, (JSValueConst *)&call);
    JS_FreeValue(ctx, call);
    if (JS_IsException(returned)) {
        if (engine->timed_out) {
            JS_FreeValue(ctx, JS_GetException(ctx));
            return answer(env, engine, "timeout", NULL, NULL, NULL);
        }
        return answer(env, engine, "error", NULL, NULL, exception_text(env, engine));
    }
    if (!JS_IsObject(returned)) {
        JS_FreeValue(ctx, returned);
        return answer(env, engine, "error", NULL, NULL, new_text(env, "intercept must return an object"));
    }
    jbyteArray outcome = string_property(env, ctx, returned, "outcome");
    jbyteArray reason = string_property(env, ctx, returned, "reason");
    jbyteArray rewritten = NULL;
    JSValue given = JS_GetPropertyStr(ctx, returned, "args");
    if (!JS_IsUndefined(given) && !JS_IsNull(given)) {
        JSValue value = JS_IsObject(given) ? JS_GetPropertyStr(ctx, given, "bytes") : JS_UNDEFINED;
        rewritten = read_bytes(env, ctx, value);
        JS_FreeValue(ctx, value);
        if (!rewritten) {
            JS_FreeValue(ctx, given);
            JS_FreeValue(ctx, returned);
            return answer(env, engine, "error", NULL, NULL,
                          new_text(env, "args.bytes must be a Uint8Array, an ArrayBuffer or a string"));
        }
    }
    JS_FreeValue(ctx, given);
    JS_FreeValue(ctx, returned);
    return answer(env, engine, "ok", outcome, rewritten, reason);
}
