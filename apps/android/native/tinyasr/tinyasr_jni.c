/*
 * Тонкий JNI-мост между Android (online.qubiteapp.app.ink.lesson.TinyAsrNative)
 * и нативной библиотекой Telegram TinyASR (include/tinyasr.h, Apache-2.0).
 * Никакой бизнес-логики здесь нет: только безопасная передача строк, PCM-буферов
 * и указателей между JVM и Rust-библиотекой libtinyasr.a.
 */
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include "tinyasr.h"

/* Перевод стандартного UTF-8 (включая 4-байтные символы) в jstring через UTF-16,
 * чтобы CheckJNI никогда не падал на нестандартных символах вне BMP. */
static jstring utf8_to_jstring(JNIEnv *env, const char *s) {
    if (!s) return NULL;
    size_t cap = strlen(s) + 1;
    jchar *buf = (jchar *)malloc(cap * sizeof(jchar));
    if (!buf) return NULL;
    size_t out = 0;
    const unsigned char *p = (const unsigned char *)s;
    while (*p) {
        uint32_t cp = 0;
        if (*p < 0x80) {
            cp = *p++;
        } else if ((*p & 0xE0) == 0xC0 && (p[1] & 0xC0) == 0x80) {
            cp = ((uint32_t)(p[0] & 0x1F) << 6) | (uint32_t)(p[1] & 0x3F);
            p += 2;
        } else if ((*p & 0xF0) == 0xE0 && (p[1] & 0xC0) == 0x80 && (p[2] & 0xC0) == 0x80) {
            cp = ((uint32_t)(p[0] & 0x0F) << 12) | ((uint32_t)(p[1] & 0x3F) << 6) | (uint32_t)(p[2] & 0x3F);
            p += 3;
        } else if ((*p & 0xF8) == 0xF0 && (p[1] & 0xC0) == 0x80 && (p[2] & 0xC0) == 0x80 && (p[3] & 0xC0) == 0x80) {
            cp = ((uint32_t)(p[0] & 0x07) << 18) | ((uint32_t)(p[1] & 0x3F) << 12) |
                 ((uint32_t)(p[2] & 0x3F) << 6) | (uint32_t)(p[3] & 0x3F);
            p += 4;
        } else {
            cp = 0xFFFD;
            p++;
        }
        if (cp <= 0xFFFF) {
            buf[out++] = (jchar)cp;
        } else if (cp <= 0x10FFFF) {
            cp -= 0x10000;
            buf[out++] = (jchar)(0xD800 + (cp >> 10));
            buf[out++] = (jchar)(0xDC00 + (cp & 0x3FF));
        } else {
            buf[out++] = 0xFFFD;
        }
    }
    jstring res = (*env)->NewString(env, buf, (jsize)out);
    free(buf);
    return res;
}

static void set_err(JNIEnv *env, jobjectArray err_out, const char *err) {
    if (!err_out || !err || !err[0]) return;
    if ((*env)->GetArrayLength(env, err_out) < 1) return;
    jstring s = utf8_to_jstring(env, err);
    if (s) {
        (*env)->SetObjectArrayElement(env, err_out, 0, s);
        (*env)->DeleteLocalRef(env, s);
    }
}

JNIEXPORT jint JNICALL
Java_online_qubiteapp_app_ink_lesson_TinyAsrNative_nativeVersion(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    return (jint)tinyasr_version();
}

JNIEXPORT jlong JNICALL
Java_online_qubiteapp_app_ink_lesson_TinyAsrNative_nativeLoad(
    JNIEnv *env, jclass cls, jstring asr_path, jstring vad_path, jobjectArray err_out
) {
    (void)cls;
    if (!asr_path || !vad_path) {
        set_err(env, err_out, "empty model path");
        return 0;
    }
    const char *asr = (*env)->GetStringUTFChars(env, asr_path, NULL);
    const char *vad = (*env)->GetStringUTFChars(env, vad_path, NULL);
    if (!asr || !vad) {
        if (asr) (*env)->ReleaseStringUTFChars(env, asr_path, asr);
        if (vad) (*env)->ReleaseStringUTFChars(env, vad_path, vad);
        return 0;
    }
    char err[512] = {0};
    tinyasr_models *m = tinyasr_load_file(asr, vad, err, sizeof(err));
    (*env)->ReleaseStringUTFChars(env, asr_path, asr);
    (*env)->ReleaseStringUTFChars(env, vad_path, vad);
    if (!m) set_err(env, err_out, err);
    return (jlong)(uintptr_t)m;
}

JNIEXPORT jboolean JNICALL
Java_online_qubiteapp_app_ink_lesson_TinyAsrNative_nativeSetPara(
    JNIEnv *env, jclass cls, jlong models, jstring para_path, jobjectArray err_out
) {
    (void)cls;
    tinyasr_models *m = (tinyasr_models *)(uintptr_t)models;
    if (!m) return JNI_FALSE;
    if (!para_path) {
        char err[512] = {0};
        int ok = tinyasr_set_para(m, NULL, 0, err, sizeof(err));
        if (!ok) set_err(env, err_out, err);
        return ok ? JNI_TRUE : JNI_FALSE;
    }
    const char *para = (*env)->GetStringUTFChars(env, para_path, NULL);
    if (!para) return JNI_FALSE;
    char err[512] = {0};
    int ok = tinyasr_set_para_file(m, para, err, sizeof(err));
    (*env)->ReleaseStringUTFChars(env, para_path, para);
    if (!ok) set_err(env, err_out, err);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_online_qubiteapp_app_ink_lesson_TinyAsrNative_nativeSetThreads(
    JNIEnv *env, jclass cls, jlong models, jint threads
) {
    (void)env;
    (void)cls;
    tinyasr_models *m = (tinyasr_models *)(uintptr_t)models;
    if (m && threads > 0) tinyasr_set_threads(m, (uint32_t)threads);
}

JNIEXPORT void JNICALL
Java_online_qubiteapp_app_ink_lesson_TinyAsrNative_nativeFree(
    JNIEnv *env, jclass cls, jlong models
) {
    (void)env;
    (void)cls;
    tinyasr_free((tinyasr_models *)(uintptr_t)models);
}

JNIEXPORT jlong JNICALL
Java_online_qubiteapp_app_ink_lesson_TinyAsrNative_nativeSessionNew(
    JNIEnv *env, jclass cls, jlong models, jstring lang, jint beam, jboolean low_cpu, jobjectArray err_out
) {
    (void)cls;
    tinyasr_models *m = (tinyasr_models *)(uintptr_t)models;
    if (!m || !lang) return 0;
    const char *l = (*env)->GetStringUTFChars(env, lang, NULL);
    if (!l) return 0;
    char err[512] = {0};
    tinyasr_session *s = tinyasr_session_new(m, l, NULL, beam > 0 ? (uint32_t)beam : 0, low_cpu ? 1 : 0, err, sizeof(err));
    (*env)->ReleaseStringUTFChars(env, lang, l);
    if (!s) set_err(env, err_out, err);
    return (jlong)(uintptr_t)s;
}

JNIEXPORT void JNICALL
Java_online_qubiteapp_app_ink_lesson_TinyAsrNative_nativeSessionSetContext(
    JNIEnv *env, jclass cls, jlong session, jstring title, jstring desc, jstring caption, jfloat score
) {
    (void)cls;
    tinyasr_session *s = (tinyasr_session *)(uintptr_t)session;
    if (!s) return;
    const char *t = title ? (*env)->GetStringUTFChars(env, title, NULL) : NULL;
    const char *d = desc ? (*env)->GetStringUTFChars(env, desc, NULL) : NULL;
    const char *c = caption ? (*env)->GetStringUTFChars(env, caption, NULL) : NULL;
    tinyasr_session_set_context(s, t, d, c, (float)score);
    if (t) (*env)->ReleaseStringUTFChars(env, title, t);
    if (d) (*env)->ReleaseStringUTFChars(env, desc, d);
    if (c) (*env)->ReleaseStringUTFChars(env, caption, c);
}

JNIEXPORT jstring JNICALL
Java_online_qubiteapp_app_ink_lesson_TinyAsrNative_nativeSessionPush(
    JNIEnv *env, jclass cls, jlong session, jfloatArray pcm, jint len
) {
    (void)cls;
    tinyasr_session *s = (tinyasr_session *)(uintptr_t)session;
    if (!s || !pcm || len <= 0) return NULL;
    jsize cap = (*env)->GetArrayLength(env, pcm);
    if (len > cap) len = cap;
    if (len <= 0) return NULL;
    jfloat *samples = (*env)->GetFloatArrayElements(env, pcm, NULL);
    if (!samples) return NULL;
    const char *json = tinyasr_session_push(s, (const float *)samples, (size_t)len);
    (*env)->ReleaseFloatArrayElements(env, pcm, samples, JNI_ABORT);
    return utf8_to_jstring(env, json);
}

JNIEXPORT jstring JNICALL
Java_online_qubiteapp_app_ink_lesson_TinyAsrNative_nativeSessionFinish(
    JNIEnv *env, jclass cls, jlong session
) {
    (void)cls;
    tinyasr_session *s = (tinyasr_session *)(uintptr_t)session;
    if (!s) return NULL;
    return utf8_to_jstring(env, tinyasr_session_finish(s));
}

JNIEXPORT void JNICALL
Java_online_qubiteapp_app_ink_lesson_TinyAsrNative_nativeSessionFree(
    JNIEnv *env, jclass cls, jlong session
) {
    (void)env;
    (void)cls;
    tinyasr_session_free((tinyasr_session *)(uintptr_t)session);
}

JNIEXPORT jlong JNICALL
Java_online_qubiteapp_app_ink_lesson_TinyAsrNative_nativeFileNew(
    JNIEnv *env, jclass cls, jlong models, jstring lang, jint beam, jobjectArray err_out
) {
    (void)cls;
    tinyasr_models *m = (tinyasr_models *)(uintptr_t)models;
    if (!m || !lang) return 0;
    const char *l = (*env)->GetStringUTFChars(env, lang, NULL);
    if (!l) return 0;
    char err[512] = {0};
    tinyasr_file *f = tinyasr_file_new(m, l, beam > 0 ? (uint32_t)beam : 0, err, sizeof(err));
    (*env)->ReleaseStringUTFChars(env, lang, l);
    if (!f) set_err(env, err_out, err);
    return (jlong)(uintptr_t)f;
}

JNIEXPORT void JNICALL
Java_online_qubiteapp_app_ink_lesson_TinyAsrNative_nativeFileSetContext(
    JNIEnv *env, jclass cls, jlong file, jstring title, jstring desc, jstring caption, jfloat score
) {
    (void)cls;
    tinyasr_file *f = (tinyasr_file *)(uintptr_t)file;
    if (!f) return;
    const char *t = title ? (*env)->GetStringUTFChars(env, title, NULL) : NULL;
    const char *d = desc ? (*env)->GetStringUTFChars(env, desc, NULL) : NULL;
    const char *c = caption ? (*env)->GetStringUTFChars(env, caption, NULL) : NULL;
    tinyasr_file_set_context(f, t, d, c, (float)score);
    if (t) (*env)->ReleaseStringUTFChars(env, title, t);
    if (d) (*env)->ReleaseStringUTFChars(env, desc, d);
    if (c) (*env)->ReleaseStringUTFChars(env, caption, c);
}

JNIEXPORT void JNICALL
Java_online_qubiteapp_app_ink_lesson_TinyAsrNative_nativeFilePush(
    JNIEnv *env, jclass cls, jlong file, jfloatArray pcm, jint len
) {
    (void)cls;
    tinyasr_file *f = (tinyasr_file *)(uintptr_t)file;
    if (!f || !pcm || len <= 0) return;
    jsize cap = (*env)->GetArrayLength(env, pcm);
    if (len > cap) len = cap;
    if (len <= 0) return;
    jfloat *samples = (*env)->GetFloatArrayElements(env, pcm, NULL);
    if (!samples) return;
    tinyasr_file_push(f, (const float *)samples, (size_t)len);
    (*env)->ReleaseFloatArrayElements(env, pcm, samples, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_online_qubiteapp_app_ink_lesson_TinyAsrNative_nativeFileFinish(
    JNIEnv *env, jclass cls, jlong file
) {
    (void)env;
    (void)cls;
    tinyasr_file_finish((tinyasr_file *)(uintptr_t)file);
}

JNIEXPORT jstring JNICALL
Java_online_qubiteapp_app_ink_lesson_TinyAsrNative_nativeFileNext(
    JNIEnv *env, jclass cls, jlong file
) {
    (void)cls;
    tinyasr_file *f = (tinyasr_file *)(uintptr_t)file;
    if (!f) return NULL;
    return utf8_to_jstring(env, tinyasr_file_next(f));
}

JNIEXPORT jfloat JNICALL
Java_online_qubiteapp_app_ink_lesson_TinyAsrNative_nativeFileProgress(
    JNIEnv *env, jclass cls, jlong file
) {
    (void)env;
    (void)cls;
    return (jfloat)tinyasr_file_progress((tinyasr_file *)(uintptr_t)file);
}

JNIEXPORT void JNICALL
Java_online_qubiteapp_app_ink_lesson_TinyAsrNative_nativeFileFree(
    JNIEnv *env, jclass cls, jlong file
) {
    (void)env;
    (void)cls;
    tinyasr_file_free((tinyasr_file *)(uintptr_t)file);
}
