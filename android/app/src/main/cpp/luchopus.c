// SPDX-License-Identifier: GPL-3.0-or-later
// Opus decoding for MirrorSession's sound (ru.toxblh.luch.OpusNative): libopus in the process, one call a packet.
// Android's MediaCodec decoder took three threads and two binder round trips per 5 ms packet, most of the receiver's
// CPU in a mirror; this takes tens of microseconds on the audio thread.
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>

#include "opus/include/opus.h"

#define FN(ret, name) JNIEXPORT ret JNICALL Java_ru_toxblh_luch_OpusNative_##name
#define D(h) ((OpusDecoder *) (intptr_t) (h))

// A decoder for `rate` Hz and `channels` (1 or 2) with the OpusHead's output gain (Q7.8 dB), or 0.
FN(jlong, create)(JNIEnv *env, jclass c, jint rate, jint channels, jint gain) {
    int err = 0;
    OpusDecoder *d = opus_decoder_create(rate, channels, &err);
    if (err != OPUS_OK || d == NULL) return 0;
    if (gain != 0 && opus_decoder_ctl(d, OPUS_SET_GAIN(gain)) != OPUS_OK) {
        opus_decoder_destroy(d);
        return 0;
    }
    return (jlong) (intptr_t) d;
}

// Decodes `len` bytes of `data` into `pcm` (16-bit, interleaved, room for `frames` of `channels`, the decoder's):
// the samples per channel, or a libopus error (< 0).
FN(jint, decode)(JNIEnv *env, jclass c, jlong h, jbyteArray data, jint len, jshortArray pcm, jint frames,
                 jint channels) {
    if (h == 0) return OPUS_INVALID_STATE;
    // An empty packet would be a loss to conceal (120 ms of it): MediaCodec gives nothing for one.
    if (len <= 0 || len > (*env)->GetArrayLength(env, data)) return OPUS_BAD_ARG;
    if (frames <= 0 || channels <= 0 || frames > (*env)->GetArrayLength(env, pcm) / channels) return OPUS_BAD_ARG;
    jbyte *in = (*env)->GetPrimitiveArrayCritical(env, data, NULL);
    if (in == NULL) return OPUS_ALLOC_FAIL;
    jshort *out = (*env)->GetPrimitiveArrayCritical(env, pcm, NULL);
    if (out == NULL) {
        (*env)->ReleasePrimitiveArrayCritical(env, data, in, JNI_ABORT);
        return OPUS_ALLOC_FAIL;
    }
    int n = opus_decode(D(h), (const unsigned char *) in, len, out, frames, 0);
    (*env)->ReleasePrimitiveArrayCritical(env, pcm, out, n > 0 ? 0 : JNI_ABORT);
    (*env)->ReleasePrimitiveArrayCritical(env, data, in, JNI_ABORT);
    return n;
}

FN(void, destroy)(JNIEnv *env, jclass c, jlong h) {
    if (h != 0) opus_decoder_destroy(D(h));
}
