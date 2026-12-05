// SPDX-License-Identifier: GPL-3.0-or-later
// AAudio for MirrorSession's sound (ru.toxblh.luch.AAudioSink): an output stream asked for exclusive and low latency
// (MMAP where the device has it), written without blocking from the audio thread. libaaudio is opened with dlopen,
// not linked: it exists from Android 8.0 and the APK runs from 5.0.
#include <dlfcn.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <time.h>

typedef struct AAudioStreamStruct AAudioStream;
typedef struct AAudioStreamBuilderStruct AAudioStreamBuilder;
typedef int32_t aaudio_result_t;

enum {
    AAUDIO_DIRECTION_OUTPUT = 0,
    AAUDIO_FORMAT_PCM_I16 = 1,
    AAUDIO_SHARING_MODE_EXCLUSIVE = 0,
    AAUDIO_PERFORMANCE_MODE_LOW_LATENCY = 12,
    AAUDIO_USAGE_GAME = 14,
    AAUDIO_CONTENT_TYPE_MOVIE = 3,
};

static struct {
    aaudio_result_t (*createBuilder)(AAudioStreamBuilder **);
    void (*setRate)(AAudioStreamBuilder *, int32_t);
    void (*setChannels)(AAudioStreamBuilder *, int32_t);
    void (*setFormat)(AAudioStreamBuilder *, int32_t);
    void (*setDirection)(AAudioStreamBuilder *, int32_t);
    void (*setSharing)(AAudioStreamBuilder *, int32_t);
    void (*setPerformance)(AAudioStreamBuilder *, int32_t);
    void (*setUsage)(AAudioStreamBuilder *, int32_t);           // Android 9
    void (*setContentType)(AAudioStreamBuilder *, int32_t);     // Android 9
    aaudio_result_t (*open)(AAudioStreamBuilder *, AAudioStream **);
    aaudio_result_t (*deleteBuilder)(AAudioStreamBuilder *);
    int32_t (*sharing)(AAudioStream *);
    int32_t (*performance)(AAudioStream *);
    int32_t (*burst)(AAudioStream *);
    int32_t (*capacity)(AAudioStream *);
    int32_t (*bufferSize)(AAudioStream *);
    aaudio_result_t (*setBufferSize)(AAudioStream *, int32_t);
    int32_t (*rate)(AAudioStream *);
    aaudio_result_t (*write)(AAudioStream *, const void *, int32_t, int64_t);
    int64_t (*framesRead)(AAudioStream *);
    aaudio_result_t (*timestamp)(AAudioStream *, clockid_t, int64_t *, int64_t *);
    int32_t (*xruns)(AAudioStream *);
    int32_t (*state)(AAudioStream *);
    aaudio_result_t (*start)(AAudioStream *);
    aaudio_result_t (*stop)(AAudioStream *);
    aaudio_result_t (*close)(AAudioStream *);
    int (*mmap)(AAudioStream *);                                // not in the NDK: null where it is not exported
    int loaded;
} A;

static int load(void) {
    if (A.loaded) return A.loaded > 0;
    void *h = dlopen("libaaudio.so", RTLD_NOW);
    A.loaded = -1;
    if (!h) return 0;
#define SYM(f, name) if (!(*(void **) &A.f = dlsym(h, name))) return 0
    SYM(createBuilder, "AAudio_createStreamBuilder");
    SYM(setRate, "AAudioStreamBuilder_setSampleRate");
    SYM(setChannels, "AAudioStreamBuilder_setChannelCount");
    SYM(setFormat, "AAudioStreamBuilder_setFormat");
    SYM(setDirection, "AAudioStreamBuilder_setDirection");
    SYM(setSharing, "AAudioStreamBuilder_setSharingMode");
    SYM(setPerformance, "AAudioStreamBuilder_setPerformanceMode");
    SYM(open, "AAudioStreamBuilder_openStream");
    SYM(deleteBuilder, "AAudioStreamBuilder_delete");
    SYM(sharing, "AAudioStream_getSharingMode");
    SYM(performance, "AAudioStream_getPerformanceMode");
    SYM(burst, "AAudioStream_getFramesPerBurst");
    SYM(capacity, "AAudioStream_getBufferCapacityInFrames");
    SYM(bufferSize, "AAudioStream_getBufferSizeInFrames");
    SYM(setBufferSize, "AAudioStream_setBufferSizeInFrames");
    SYM(rate, "AAudioStream_getSampleRate");
    SYM(write, "AAudioStream_write");
    SYM(framesRead, "AAudioStream_getFramesRead");
    SYM(timestamp, "AAudioStream_getTimestamp");
    SYM(xruns, "AAudioStream_getXRunCount");
    SYM(state, "AAudioStream_getState");
    SYM(start, "AAudioStream_requestStart");
    SYM(stop, "AAudioStream_requestStop");
    SYM(close, "AAudioStream_close");
#undef SYM
    *(void **) &A.setUsage = dlsym(h, "AAudioStreamBuilder_setUsage");
    *(void **) &A.setContentType = dlsym(h, "AAudioStreamBuilder_setContentType");
    *(void **) &A.mmap = dlsym(h, "AAudioStream_isMMapUsed");
    A.loaded = 1;
    return 1;
}

#define S(h) ((AAudioStream *) (intptr_t) (h))
#define FN(ret, name) JNIEXPORT ret JNICALL Java_ru_toxblh_luch_AAudioSink_##name

// The stream, or 0 with the AAudio error in err[0] (-1: no AAudio here).
FN(jlong, open)(JNIEnv *env, jclass c, jint rate, jint channels, jboolean exclusive, jintArray err) {
    jint e = -1;
    AAudioStream *s = NULL;
    if (load()) {
        AAudioStreamBuilder *b;
        e = A.createBuilder(&b);
        if (e == 0) {
            A.setDirection(b, AAUDIO_DIRECTION_OUTPUT);
            A.setRate(b, rate);
            A.setChannels(b, channels);
            A.setFormat(b, AAUDIO_FORMAT_PCM_I16);
            A.setPerformance(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
            if (exclusive) A.setSharing(b, AAUDIO_SHARING_MODE_EXCLUSIVE);
            if (A.setUsage) A.setUsage(b, AAUDIO_USAGE_GAME);
            if (A.setContentType) A.setContentType(b, AAUDIO_CONTENT_TYPE_MOVIE);
            e = A.open(b, &s);
            A.deleteBuilder(b);
        }
    }
    (*env)->SetIntArrayRegion(env, err, 0, 1, &e);
    return e == 0 ? (jlong) (intptr_t) s : 0;
}

// {sharing, performance, burst, capacity, buffer size, rate, MMAP (1, 0, -1 not known)}
FN(void, info)(JNIEnv *env, jclass c, jlong h, jintArray out) {
    jint v[7] = {A.sharing(S(h)), A.performance(S(h)), A.burst(S(h)), A.capacity(S(h)), A.bufferSize(S(h)),
                 A.rate(S(h)), A.mmap ? (A.mmap(S(h)) ? 1 : 0) : -1};
    (*env)->SetIntArrayRegion(env, out, 0, 7, v);
}

// Frames taken, without blocking; below zero an AAudio error.
FN(jint, write)(JNIEnv *env, jclass c, jlong h, jshortArray pcm, jint fromShort, jint frames) {
    jshort *p = (*env)->GetPrimitiveArrayCritical(env, pcm, NULL);
    if (!p) return -1;
    aaudio_result_t n = A.write(S(h), p + fromShort, frames, 0);
    (*env)->ReleasePrimitiveArrayCritical(env, pcm, p, JNI_ABORT);
    return n;
}

// {frame, CLOCK_MONOTONIC ns} of the frame at the speaker; false while there is none.
FN(jboolean, timestamp)(JNIEnv *env, jclass c, jlong h, jlongArray out) {
    int64_t v[2];
    if (A.timestamp(S(h), CLOCK_MONOTONIC, &v[0], &v[1]) != 0) return JNI_FALSE;
    (*env)->SetLongArrayRegion(env, out, 0, 2, (jlong *) v);
    return JNI_TRUE;
}

FN(jlong, framesRead)(JNIEnv *env, jclass c, jlong h) { return A.framesRead(S(h)); }
FN(jint, xruns)(JNIEnv *env, jclass c, jlong h) { return A.xruns(S(h)); }
// AAUDIO_STREAM_STATE_*: 13 DISCONNECTED once the route it played to is gone.
FN(jint, state)(JNIEnv *env, jclass c, jlong h) { return A.state(S(h)); }
FN(jint, setBufferSize)(JNIEnv *env, jclass c, jlong h, jint frames) { return A.setBufferSize(S(h), frames); }
FN(jint, start)(JNIEnv *env, jclass c, jlong h) { return A.start(S(h)); }

FN(void, close)(JNIEnv *env, jclass c, jlong h) {
    A.stop(S(h));
    A.close(S(h));
}
