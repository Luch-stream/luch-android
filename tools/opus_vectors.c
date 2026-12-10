// SPDX-License-Identifier: GPL-3.0-or-later
// Makes OpusNativeTest's packets (android/app/src/androidTest/assets/opus/): Opus as luchd sends it (5 ms frames,
// restricted low delay, CBR), mono and stereo, encoded by the libopus in the APK (android/app/src/main/cpp/opus, fixed
// point, plain C), and what that libopus decodes them to as OpusNative does (the pre-skip left out, 16-bit
// interleaved): CRC-32s of the whole sound with no output gain, with -6 dB of it, and with packet LOST missing, for the
// test to match on the device bit for bit. Android's own encoder makes only 20 ms packets.
//
//   tools/opus_vectors.sh   (builds this with the APK's libopus and runs it)
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>

#include "opus.h"

#define RATE 48000
#define FRAME 240           // 5 ms
#define PACKETS 400         // 2 s
#define LOST 100            // the packet left out for the loss's CRC
#define GAIN (-1536)        // -6 dB in Q7.8

static uint32_t crc_table[256];

static void crc_init(void) {
    for (uint32_t i = 0; i < 256; i++) {
        uint32_t c = i;
        for (int k = 0; k < 8; k++) c = c & 1 ? 0xEDB88320u ^ (c >> 1) : c >> 1;
        crc_table[i] = c;
    }
}

static uint32_t crc_add(uint32_t crc, const int16_t *s, int n) {
    for (int i = 0; i < n; i++) {
        uint8_t b[2] = {(uint8_t) (s[i] & 0xff), (uint8_t) ((uint16_t) s[i] >> 8)};
        for (int k = 0; k < 2; k++) crc = crc_table[(crc ^ b[k]) & 0xff] ^ (crc >> 8);
    }
    return crc;
}

/** The sound: 440 Hz left (and mono), 1 kHz right, at a third of full scale, with a little noise. */
static void source(int16_t *pcm, int channels) {
    uint32_t seed = 7;
    for (int i = 0; i < PACKETS * FRAME; i++) {
        double t = (double) i / RATE;
        for (int c = 0; c < channels; c++) {
            seed = seed * 1664525u + 1013904223u;
            double noise = ((int32_t) seed >> 8) / 8388608.0 * 0.01;
            double v = 0.33 * sin(2 * M_PI * (c == 0 ? 440 : 1000) * t) + noise;
            pcm[i * channels + c] = (int16_t) lrint(v * 32767);
        }
    }
}

/** CRC of what OpusNative gives for the packets, packet {@code lost} (or none, -1) never decoded. */
static uint32_t decoded(unsigned char **p, int *len, int channels, int gain, int skip, int lost, long *samples) {
    int err;
    OpusDecoder *d = opus_decoder_create(RATE, channels, &err);
    if (err != OPUS_OK) exit(1);
    if (gain != 0 && opus_decoder_ctl(d, OPUS_SET_GAIN(gain)) != OPUS_OK) exit(1);
    int16_t out[5760 * 2];
    uint32_t crc = 0xffffffffu;
    *samples = 0;
    for (int i = 0; i < PACKETS; i++) {
        if (i == lost) continue;
        int n = opus_decode(d, p[i], len[i], out, 5760, 0);
        if (n != FRAME) {
            fprintf(stderr, "packet %d: %d\n", i, n);
            exit(1);
        }
        int drop = skip < n ? skip : n;
        skip -= drop;
        crc = crc_add(crc, out + drop * channels, (n - drop) * channels);
        *samples += (n - drop) * channels;
    }
    opus_decoder_destroy(d);
    return crc ^ 0xffffffffu;
}

static void one(const char *dir, const char *name, int channels, FILE *json, int last) {
    int err;
    OpusEncoder *e = opus_encoder_create(RATE, channels, OPUS_APPLICATION_RESTRICTED_LOWDELAY, &err);
    if (err != OPUS_OK) exit(1);
    opus_encoder_ctl(e, OPUS_SET_BITRATE(channels * 64000));
    opus_encoder_ctl(e, OPUS_SET_VBR(0));
    opus_int32 lookahead = 0;
    opus_encoder_ctl(e, OPUS_GET_LOOKAHEAD(&lookahead));
    int16_t *pcm = malloc(sizeof(int16_t) * PACKETS * FRAME * channels);
    source(pcm, channels);
    unsigned char *p[PACKETS];
    int len[PACKETS];
    char path[1024];
    snprintf(path, sizeof path, "%s/%s.bin", dir, name);
    FILE *f = fopen(path, "wb");
    if (!f) exit(1);
    for (int i = 0; i < PACKETS; i++) {
        p[i] = malloc(1500);
        len[i] = opus_encode(e, pcm + i * FRAME * channels, FRAME, p[i], 1500);
        if (len[i] <= 0) exit(1);
        // Each packet: its length (16-bit little-endian), then its bytes.
        fputc(len[i] & 0xff, f);
        fputc(len[i] >> 8, f);
        fwrite(p[i], 1, len[i], f);
    }
    fclose(f);
    opus_encoder_destroy(e);
    long n0, n1, n2;
    uint32_t plain = decoded(p, len, channels, 0, lookahead, -1, &n0);
    uint32_t gained = decoded(p, len, channels, GAIN, lookahead, -1, &n1);
    uint32_t lost = decoded(p, len, channels, 0, lookahead, LOST, &n2);
    fprintf(json, "  \"%s\": {\"channels\": %d, \"packets\": %d, \"frame\": %d, \"pre_skip\": %d, \"samples\": %ld, "
                  "\"crc\": %u, \"gain\": %d, \"crc_gain\": %u, \"lost\": %d, \"samples_lost\": %ld, \"crc_lost\": %u}%s\n",
            name, channels, PACKETS, FRAME, lookahead, n0, plain, GAIN, gained, LOST, n2, lost, last ? "" : ",");
    for (int i = 0; i < PACKETS; i++) free(p[i]);
    free(pcm);
}

int main(int argc, char **argv) {
    if (argc != 2) {
        fprintf(stderr, "usage: %s <assets/opus>\n", argv[0]);
        return 2;
    }
    crc_init();
    char path[1024];
    snprintf(path, sizeof path, "%s/expected.json", argv[1]);
    FILE *json = fopen(path, "w");
    if (!json) return 1;
    fprintf(json, "{\n  \"libopus\": \"%s\",\n", opus_get_version_string());
    one(argv[1], "mono_5ms", 1, json, 0);
    one(argv[1], "stereo_5ms", 2, json, 1);
    fprintf(json, "}\n");
    fclose(json);
    return 0;
}
