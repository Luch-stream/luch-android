// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import static ru.toxblh.luch.FairPlayTables.DESCRIPTOR_PREFIX;
import static ru.toxblh.luch.FairPlayTables.DESCRIPTOR_SUFFIX;
import static ru.toxblh.luch.FairPlayTables.FIRST_INPUT_MASK;
import static ru.toxblh.luch.FairPlayTables.FIRST_POSITIONS;
import static ru.toxblh.luch.FairPlayTables.FIRST_TABLES;
import static ru.toxblh.luch.FairPlayTables.FIXED_BLOCK;
import static ru.toxblh.luch.FairPlayTables.INV_SBOX;
import static ru.toxblh.luch.FairPlayTables.KDF_PREFIX;
import static ru.toxblh.luch.FairPlayTables.KDF_SUFFIX;
import static ru.toxblh.luch.FairPlayTables.M1_PAYLOAD;
import static ru.toxblh.luch.FairPlayTables.M3_LABEL;
import static ru.toxblh.luch.FairPlayTables.MD5_K;
import static ru.toxblh.luch.FairPlayTables.MD5_SHIFT;
import static ru.toxblh.luch.FairPlayTables.MESSAGE_IV;
import static ru.toxblh.luch.FairPlayTables.MESSAGE_KEY0;
import static ru.toxblh.luch.FairPlayTables.MESSAGE_KEY10;
import static ru.toxblh.luch.FairPlayTables.MESSAGE_MIDDLE_KEYS;
import static ru.toxblh.luch.FairPlayTables.MIX_BASES;
import static ru.toxblh.luch.FairPlayTables.SAP_HASH0;
import static ru.toxblh.luch.FairPlayTables.SAP_MATRIX0;
import static ru.toxblh.luch.FairPlayTables.SAP_SEED;
import static ru.toxblh.luch.FairPlayTables.SECOND_OUTPUT_MASK;
import static ru.toxblh.luch.FairPlayTables.SECOND_POSITIONS;
import static ru.toxblh.luch.FairPlayTables.SECOND_TABLES;
import static ru.toxblh.luch.FairPlayTables.SESSION_KEY0;
import static ru.toxblh.luch.FairPlayTables.SUBSTITUTION_BASES;

/**
 * FairPlay SAP, the sender's side, and the AES of Apple's older AirPlay (what an Apple TV 3, a Roku, a projector's
 * AirPlay receiver or a UxPlay-like receiver needs before it mirrors or plays). A port of luch-linux
 * airplay/fairplay.rs, byte for byte, itself ported from doubletake's sequence (https://github.com/omarroth/doubletake,
 * Copyright Omar Roth, LGPL-3.0-or-later; it rests on UxPlay's and earlier projects' reverse engineering).
 * <ol>
 * <li>{@code POST /fp-setup} m1 (16 bytes) answers m2 (142): the receiver's 128-byte SAP in one of four modes; m3
 * (164) carries ours, encrypted the same way, and a 20-byte exchange value of both; m4 (32) repeats that value.</li>
 * <li>The stream's AES key is ours, random; {@code ekey} (72 bytes, {@link Sap#wrap}) wraps it for the receiver.</li>
 * <li>After the raw pair-verify ({@link RawVerify}) the receiver plays with SHA-512(key || secret)[:16], without it
 * with the key as it is ({@link #streamKey}).</li>
 * <li>The picture: AES-128-CTR, one keystream over all frames ({@link #videoKeys}, {@link Ctr}); the sound:
 * AES-128-CBC of each packet's whole blocks ({@link #cbcEncrypt}).</li>
 * </ol>
 * Never log what goes through here: keys.
 */
final class FairPlay {
    private FairPlay() {
    }

    private static final byte[] EKEY_HEADER = {
            'F', 'P', 'L', 'Y', 0x01, 0x02, 0x01, 0x00, 0x00, 0x00, 0x00, 0x3c, 0x00, 0x00, 0x00, 0x00};

    // ---------- the SAP hash: FairPlay's own, not a standard one ----------

    private static int rot(int x, int n) {
        n &= 7;
        return ((x << n) | (x >>> (8 - n))) & 0xff;
    }

    private static int rotateOrZero(int x, int n) {
        return n == 0 ? 0 : rot(x, n);
    }

    private static int si(int i) {
        return SAP_SEED[i % 21] & 0xff;
    }

    private static int wideSeed(int input, int count) {
        if (count == 0) return SAP_SEED[0] & 0xff;
        long i = input;
        long right = count > 8 ? 0 : i >> (8 - count);
        return SAP_SEED[(int) (((i << count) | right) % SAP_SEED.length)] & 0xff;
    }

    private static int majority(int a, int b, int c) {
        return (a ^ ((a ^ b) & (a ^ c))) & 0xff;
    }

    private static int selectBits(int mask, int ifSet, int ifClear) {
        return (ifClear ^ ((ifSet ^ ifClear) & mask)) & 0xff;
    }

    private static int square(int v) {
        return (v * v) & 0xff;
    }

    private static int cube(int v) {
        return (v * v * v) & 0xff;
    }

    private static int u8(long v) {
        return (int) (v & 0xff);
    }

    private static int not(int v) {
        return ~v & 0xff;
    }

    private static int neg(int v) {
        return -v & 0xff;
    }

    /** The SAP hash of the 64-byte block at {@code off}. */
    static byte[] sapHash(byte[] block, int off) {
        int[] hash = ints(SAP_HASH0), matrix = ints(SAP_MATRIX0), aux = new int[10], work = new int[210];
        // The input in reversed four-byte groups, repeated.
        for (int i = 0; i < 210; i++) work[i] = block[off + ((i & 63) ^ 3)] & 0xff;
        // The index's u32 underflow changes the first of the four passes.
        for (long i = 0; i < 840; i++) {
            int x = work[(int) (((i - 155) & 0xffffffffL) % 210)];
            int y = work[(int) (((i - 57) & 0xffffffffL) % 210)];
            int z = work[(int) (((i - 13) & 0xffffffffL) % 210)];
            int w = work[(int) (i % 210)];
            work[(int) (i % 210)] = u8(rot(y, 5) + (rot(z, 3) ^ w) - rot(x, 7));
        }
        new Circuit(hash, matrix, aux, work).run();
        int[] out = new int[16];
        System.arraycopy(aux, 0, out, 0, 3);
        System.arraycopy(aux, 3, out, 4, 7);
        for (int i = 0; i < 16; i++) out[i] = u8(out[i] + 0xe1);
        out[3] = 0x3d;
        out[11] = 0x3c;
        out[10] ^= aux[3] ^ 133;
        for (int i = 0; i < 210; i++) {
            int v = work[i];
            if (i < matrix.length) v ^= matrix[i];
            if (i < hash.length) v ^= hash[i];
            out[i & 15] ^= v;
        }
        for (int i = 0; i < 256; i++) {
            int v = rot(out[(i + 16 - 7) & 15], 1) ^ rot(out[(i + 16 - 5) & 15], 6) ^ rot(out[(i + 16 - 1) & 15], 5);
            out[i & 15] ^= v;
        }
        byte[] b = new byte[16];
        for (int i = 0; i < 16; i++) b[i] = (byte) out[i];
        return b;
    }

    private static int[] ints(byte[] b) {
        int[] r = new int[b.length];
        for (int i = 0; i < b.length; i++) r[i] = b[i] & 0xff;
        return r;
    }

    /** The hash's nonlinear part; every byte operation wraps (as the Rust's {@code wrapping_*}). */
    private static final class Circuit {
        final int[] hash, matrix, aux, work;

        Circuit(int[] hash, int[] matrix, int[] aux, int[] work) {
            this.hash = hash;
            this.matrix = matrix;
            this.aux = aux;
            this.work = work;
        }

        int hi(int i) {
            return hash[i % 20];
        }

        int h(int i) {
            return hi(work[i]);
        }

        int m(int i) {
            return matrix[work[i] % 35];
        }

        int s(int i) {
            return si(work[i]);
        }

        int ma(int i) {
            return matrix[aux[i] % 35];
        }

        void run() {
            int v = selectBits(92, work[64], work[99] / 3) & wideSeed(s(206), 4);
            matrix[12] = u8(0x14 + v);
            work[4] = u8(2 * square(work[99] / 5));
            v = u8(square(m(203)) * work[190]);
            work[153] ^= v;
            hash[3] = 0x13 ^ ((s(205) >> 1) & 0x10);
            v = s(36) & not(9);
            work[33] = u8(work[33] - v);
            aux[5] = u8(((m(67) & not(2)) | 1 | ((h(181) >> 6) & 2) | (hash[3] & 0x10)) - 15);
            matrix[12] = 0x07;
            work[2] = u8(work[2] - 64);
            hash[19] = s(58);
            aux[4] = u8(92 - m(32));
            aux[9] = u8(m(15) + 0x9e);
            v = si(aux[9]) / 5;
            work[34] = u8(work[34] + v);
            v = 0xe6 ^ ((hi(aux[9]) >> 1) & 0x66);
            hash[19] = u8(hash[19] + v);
            v = u8(3 * rotateOrZero(work[72], neg(s(190)) & 7) - 9 * s(126));
            work[15] ^= v;
            v = cube(m(181));
            hash[15] ^= v;
            matrix[4] ^= work[202] / 3;
            v = cube(majority(u8(92 - hi(aux[4])), not(work[105]), 0xc6));
            matrix[1] = u8(matrix[1] + v);
            v = u8((long) (224 | (s(92) & 27)) * m(41) / 3);
            hash[19] ^= v;
            v = rotateOrZero(92, neg(work[5]) & 7);
            work[140] = u8(work[140] + v);
            v = majority(not(work[4]) ^ m(12), work[182], 192);
            matrix[12] = u8(matrix[12] + v);
            work[36] = u8(work[36] + 125);
            work[124] = rot(majority(majority(work[138], hash[15], 74), h(43), 95), 4);
            int auxHash = hi(aux[9]);
            aux[1] = 0x4c & not(auxHash & u8(s(68) << 1));
            aux[2] = u8(222 - majority(
                    u8(((long) work[177] + s(79)) >> 1),
                    u8(3L * work[148] / 5),
                    matrix[1]));
            v = u8(((ma(4) & not(0x60)) | auxHash | 8) - (rot(work[33], 2) | 128));
            matrix[16] = u8(matrix[16] + v);
            v = ma(2);
            hash[14] ^= v;
            v = majority(
                    rotateOrZero(si(h(201)), u8(m(112) << 1) & 6),
                    ((h(208) & not(0x7c)) | (h(164) & 0x7c)) / 5,
                    37);
            work[19] = u8(work[19] + v);
            matrix[8] = rotateOrZero(140, neg(square(s(45))) & 7) ^ aux[4];
            work[190] = 56;
            work[53] = not((h(83) | 204) / 5);
            v = h(41);
            hash[13] = u8(hash[13] + v);
            hash[10] = majority(ma(4), work[2], aux[2]) / 15;
            aux[3] = u8(92 - square(0x28 | (ma(1) & (0x12 | (s(2) & 4)))));
            int seedBits = si(aux[4]);
            matrix[13] ^= seedBits;
            aux[6] = u8(92 + square(majority(u8(m(179) - 38), aux[2], 177)));
            int expansionBits = majority(u8(aux[3] + (aux[4] & 74)), not(seedBits), 121);
            v = u8(m(89) + majority(expansionBits ^ 0xa6, aux[4], 4));
            work[47] ^= v;
            aux[7] = u8(seedBits / 3 - ma(9)
                    - (0x14 | (work[151] & ((aux[4] & 0x88) | 0x62)) | (aux[4] & 0x22)));
            int expandedSelector = expansionBits ^ ((aux[4] & 0xca) >> 1) ^ 75;
            v = 0x80 | (majority(aux[7], work[151], 0x20) & 0x64) | (seedBits & 0x44) | (ma(9) & 0x1b);
            aux[9] = u8(aux[9] + v);
            matrix[33] ^= work[26];
            matrix[30] = u8(aux[9] / 3 - ((aux[4] & not(8)) | 0x13)) ^ h(122);
            work[22] = (m(90) & 0x1b) | 0x44;
            long wide = selectBits(71, matrix[expandedSelector % 35], si(aux[5]));
            matrix[18] = u8(matrix[18] + u8((wide * wide * wide) >> 1));
            v = s(92);
            matrix[5] = u8(matrix[5] - v);
            v = u8((long) selectBits(aux[3], ma(3), selectBits(16, m(183), work[41]))
                    * selectBits(expandedSelector, h(59), work[17]));
            matrix[18] ^= v;
            matrix[22] = u8(majority(
                    selectBits(hash[14] | 28, (work[7] & 28) | 0x82, h(93)),
                    rotateOrZero(ma(4), rotateOrZero(work[11], neg(m(28)) & 7) & 7),
                    matrix[33]) + 74);
            v = majority(majority(aux[3], aux[4], 214), si(h(39) ^ 217), aux[6]);
            hash[15] = u8(hash[15] - v);

            int hash9 = hi(aux[9]);
            int indexedHash = hi(u8(aux[4] / 3 - (aux[9] | work[22]))
                    ^ aux[6]
                    ^ (((m(57) | hash9) & (0x52 | (aux[9] & 0x0d))) | (((m(57) & hash9) | aux[9]) & 0x20)));
            aux[6] = square(square(h(99))) | ma(9);
            v = u8(rotateOrZero(h(151) | s(202), h(50) & 7) + majority(
                    h(4),
                    u8(((long) selectBits(matrix[16], indexedHash, m(138)) + selectBits(17, work[33], s(39))) / 5),
                    147));
            aux[1] = u8(aux[1] + v);
            aux[0] = selectBits(
                    hash[10] & 7,
                    ma(6) & h(209),
                    selectBits(0x47, rotateOrZero(s(127), ma(6) & 7), u8(si(ma(5)) << 1)));
            int selectedSquare = selectBits(198, square(m(14)), h(145) ^ aux[0]);
            int seed9 = si(aux[9]);
            int hash3 = hi(aux[3]);
            v = (u8(hash3 << 1) & ((work[25] & 0x96) | (seed9 & 8))) | (seed9 & 0x40);
            matrix[2] = u8(matrix[2] + v);
            v = selectBits(34, work[97], ma(3) & (aux[0] ^ m(100)));
            matrix[14] = u8(matrix[14] - v);
            v = u8(majority(majority(s(17), hash3, aux[0]), work[50] / 3, 0x76) << 1);
            work[23] ^= v;
            hash[17] = 115;
            hash[13] = ((majority(hi(aux[7]), work[10], 82) >> 1) & 0x68) | (h(39) & 0x17);
            v = work[113] & 9;
            matrix[33] = u8(matrix[33] - v);
            v = (aux[3] & not(0x20)) | ((work[110] >> 1) & 0x20);
            matrix[28] = u8(matrix[28] - v);
            work[95] = si(aux[3]);
            hash[15] = majority(u8(work[95] - 48), not(work[184]), 189)
                    & cube(majority(aux[7], si(aux[1]), 0xaa));
            matrix[22] = u8(matrix[22] + work[183]);
            v = u8(3 * s(1));
            aux[4] ^= v;
            v = u8((long) 198 * majority(s(178), ma(1), 209) * h(13) * (s(26) >> 1));
            aux[5] = u8(aux[5] + v);
            aux[8] = selectBits(10, ma(3), ma(9));
            v = selectBits(hash[15], aux[5] / 15, cube(hi(aux[6]) | 81));
            matrix[18] = u8(matrix[18] - v);
            v = u8(si(hi(aux[1])) / 3 - h(160));
            aux[1] = u8(aux[1] + v);
            hash[16] = u8(147 - majority(
                    aux[0],
                    majority(s(69), work[172], u8(aux[2] - selectedSquare + 77)),
                    0xc2 | (aux[0] & 5)));
            v = wideSeed(
                    majority(s(155), work[105], 141),
                    majority(s(168), h(29), 6) & 7);
            hash[3] = u8(hash[3] - v);
            work[5] = rotateOrZero(0x38, neg(h(61) / 5) & 7) ^ (not(ma(8)) / 5);
            work[198] = u8(work[198] + work[3]);
            wide = 162 | ma(9);
            work[164] = u8(work[164] + u8(wide * wide / 5));
            aux[2] = majority(
                    rotateOrZero(139, neg(aux[5]) & 6),
                    hi(aux[3]),
                    12) | selectBits(95, cube(seed9), hi(aux[7]));
            v = (16 | ((work[103] | 60) & (aux[2] | (work[103] & 32)))) / 3;
            matrix[12] = u8(matrix[12] + v);
            v = 0x12
                    | (selectBits(aux[9], selectBits(matrix[8], work[35], aux[7]), aux[8] / 3)
                    & (0x4d | ((work[172] >> 1) & 0x20)));
            work[143] = u8(work[143] - v);
            matrix[29] = 162;
            v = majority(
                    m(149) ^ square(work[43]),
                    selectBits(95, h(125), si(aux[1])) >> 1,
                    115);
            hash[15] = u8(hash[15] + v);
            v = hi(aux[7]);
            aux[9] = u8(aux[9] - v);
            v = square(rotateOrZero(ma(5), u8((long) neg(m(17)) * (m(17) & 1))));
            hash[7] = u8(hash[7] - v);
            v = u8(cube(s(202)) - work[184]);
            matrix[8] = u8(matrix[8] + v);
            hash[16] = u8(m(102) << 1) & 0x84;
            aux[6] ^= si(aux[7]) >> 1;
            v = u8(h(191) - selectBits(177, si(si(aux[1])), u8(s(80) << 1)));
            hash[7] = u8(hash[7] - v);
            hash[6] = h(119);
            hash[12] = (hi(aux[8]) ^ u8(m(71) + m(15)))
                    & majority((work[118] & not(0x2c)) | 2, square(hi(aux[9])), 27);
            int digestIndex = selectBits(
                    0xa9,
                    u8(s(57) * 231),
                    majority(work[32], ma(1), 23)) / 5;
            int seedSample = si(aux[6]);
            aux[5] = majority(
                    (seedSample & 0x1c) | (h(82) & 0xa2) | (si(digestIndex) & 0x41),
                    majority(cube(hi(aux[7])), work[82], 92),
                    192) ^ digestIndex;
            v = u8((long) 2 * hi(aux[9]) * work[5]
                    - (rotateOrZero(aux[4], seedSample & 7) & u8(aux[3] + 110)));
            matrix[25] ^= v;
        }
    }

    // ---------- FairPlay's MD5: the standard rounds, big-endian words, the schedule changed after round 31 ----------

    private static final int SWAP = 0, CYCLE = 1, KDF = 2;

    static int[] md5Compress(int[] state, byte[] block, int off, int mutation) {
        int[] msg = new int[16];
        for (int i = 0; i < 16; i++) msg[i] = be32(block, off + 4 * i);
        int a = state[0], b = state[1], c = state[2], d = state[3];
        for (int round = 0; round < 64; round++) {
            int f, word;
            if (round < 16) {
                f = (b & c) | (~b & d);
                word = round;
            } else if (round < 32) {
                f = (d & b) | (~d & c);
                word = (5 * round + 1) & 15;
            } else if (round < 48) {
                f = b ^ c ^ d;
                word = (3 * round + 5) & 15;
            } else {
                f = c ^ (b | ~d);
                word = (7 * round) & 15;
            }
            int rotated = Integer.rotateLeft(a + f + MD5_K[round] + msg[word], MD5_SHIFT[round]);
            int nb = b + rotated;
            a = d;
            d = c;
            c = b;
            b = nb;
            if (round == 31) mutate(msg, a, b, c, d, mutation);
        }
        return new int[]{state[0] + a, state[1] + b, state[2] + c, state[3] + d};
    }

    private static void swap(int[] m, int i, int j) {
        int t = m[i];
        m[i] = m[j];
        m[j] = t;
    }

    private static void mutate(int[] msg, int a, int b, int c, int d, int mutation) {
        int[] n = {a & 15, b & 15, c & 15, d & 15, a >>> 4 & 15, b >>> 4 & 15, c >>> 4 & 15, d >>> 4 & 15};
        if (mutation == SWAP) {
            for (int i = 0; i < 8; i++) swap(msg, i, n[i]);
        } else if (mutation == CYCLE) {
            int first = msg[n[0]];
            for (int i = 0; i < 7; i++) msg[n[i]] = msg[n[i + 1]];
            msg[n[7]] = first;
        } else {
            swap(msg, a & 15, b & 15);
            swap(msg, c & 15, d & 15);
            for (int shift = 4; shift <= 12; shift += 4) swap(msg, a >>> shift & 15, b >>> shift & 15);
        }
    }

    private static int be32(byte[] b, int off) {
        return (b[off] & 0xff) << 24 | (b[off + 1] & 0xff) << 16 | (b[off + 2] & 0xff) << 8 | (b[off + 3] & 0xff);
    }

    private static void putBe32(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static void putLe32(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
        b[off + 2] = (byte) (v >>> 16);
        b[off + 3] = (byte) (v >>> 24);
    }

    static int[] wordsLe(byte[] b) {
        int[] w = new int[4];
        for (int i = 0; i < 4; i++) {
            w[i] = (b[4 * i] & 0xff) | (b[4 * i + 1] & 0xff) << 8 | (b[4 * i + 2] & 0xff) << 16
                    | (b[4 * i + 3] & 0xff) << 24;
        }
        return w;
    }

    static byte[] bytesBe(int[] w) {
        byte[] out = new byte[16];
        for (int i = 0; i < 4; i++) putBe32(out, 4 * i, w[i]);
        return out;
    }

    // ---------- the SAP messages: inverse AES rounds with FairPlay's own middle round keys, CBC over 8 blocks ----------

    private static int gfMul(int a, int b) {
        int p = 0;
        while (b != 0) {
            if ((b & 1) != 0) p ^= a;
            int high = a & 0x80;
            a = (a << 1) & 0xff;
            if (high != 0) a ^= 0x1b;
            b >>= 1;
        }
        return p;
    }

    private static void xor16(byte[] s, byte[] k) {
        for (int i = 0; i < 16; i++) s[i] ^= k[i];
    }

    private static void shiftRows(byte[] s, boolean inverse) {
        byte[] prev = s.clone();
        for (int row = 0; row < 4; row++) {
            for (int col = 0; col < 4; col++) {
                int from = inverse ? (col + 4 - row) & 3 : (col + row) & 3;
                s[4 * col + row] = prev[4 * from + row];
            }
        }
    }

    private static final int[] MIX = {2, 3, 1, 1}, INV_MIX = {14, 11, 13, 9};

    private static void mixColumns(byte[] s, boolean inverse) {
        int[] m = inverse ? INV_MIX : MIX;
        for (int col = 0; col < 4; col++) {
            int o = col * 4;
            int[] v = {s[o] & 0xff, s[o + 1] & 0xff, s[o + 2] & 0xff, s[o + 3] & 0xff};
            for (int r = 0; r < 4; r++) {
                int acc = 0;
                for (int k = 0; k < 4; k++) acc ^= gfMul(v[k], m[(k + 4 - r) & 3]);
                s[o + r] = (byte) acc;
            }
        }
    }

    private static final byte[] SBOX = new byte[256];

    static {
        for (int enc = 0; enc < 256; enc++) SBOX[INV_SBOX[enc] & 0xff] = (byte) enc;
    }

    private static void substitute(byte[] s, byte[] box) {
        for (int i = 0; i < 16; i++) s[i] = box[s[i] & 0xff];
    }

    private static void decryptBlock(byte[] s, int mode) {
        xor16(s, MESSAGE_KEY10);
        for (int round = 9; round >= 1; round--) {
            shiftRows(s, true);
            substitute(s, INV_SBOX);
            xor16(s, MESSAGE_MIDDLE_KEYS[mode][round - 1]);
            mixColumns(s, true);
        }
        shiftRows(s, true);
        substitute(s, INV_SBOX);
        xor16(s, MESSAGE_KEY0);
    }

    private static void encryptBlock(byte[] s, int mode) {
        xor16(s, MESSAGE_KEY0);
        substitute(s, SBOX);
        shiftRows(s, false);
        for (byte[] key : MESSAGE_MIDDLE_KEYS[mode]) {
            mixColumns(s, false);
            xor16(s, key);
            substitute(s, SBOX);
            shiftRows(s, false);
        }
        xor16(s, MESSAGE_KEY10);
    }

    /** The 128 bytes of a SAP message's body (bytes 16..144 of {@code message}, its mode at byte 12), decrypted. */
    static byte[] decryptMessage(byte[] message) {
        int mode = message[12] & 0xff;
        byte[] out = new byte[128];
        for (int block = 0; block < 8; block++) {
            int start = 16 + block * 16;
            byte[] s = Arrays.copyOfRange(message, start, start + 16);
            decryptBlock(s, mode);
            for (int i = 0; i < 16; i++) {
                byte chain = block == 0 ? MESSAGE_IV[mode][i] : message[start - 16 + i];
                out[block * 16 + i] = (byte) (s[i] ^ chain);
            }
        }
        return out;
    }

    private static void checkMode(int mode) throws IOException {
        if (mode < 0 || mode >= MESSAGE_IV.length) throw new IOException("FairPlay mode " + mode + " is unknown");
    }

    /** A SAP value encrypted in {@code mode}: the body of a message. */
    static byte[] encryptMessage(int mode, byte[] plain) throws IOException {
        checkMode(mode);
        byte[] out = new byte[128];
        byte[] chain = MESSAGE_IV[mode];
        for (int block = 0; block < 8; block++) {
            byte[] s = Arrays.copyOfRange(plain, block * 16, block * 16 + 16);
            xor16(s, chain);
            encryptBlock(s, mode);
            System.arraycopy(s, 0, out, block * 16, 16);
            chain = s;
        }
        return out;
    }

    /** The 128-byte {@code body} at {@code off}, decrypted in {@code mode}. */
    static byte[] decryptBody(int mode, byte[] body, int off) throws IOException {
        checkMode(mode);
        byte[] m = new byte[144];
        m[12] = (byte) mode;
        System.arraycopy(body, off, m, 16, 128);
        return decryptMessage(m);
    }

    // ---------- the key's wrapping ----------

    /** prefix || a || b || suffix, MD5-padded to 320 bytes. */
    private static byte[] padded(byte[] prefix, byte[] a, byte[] b, byte[] suffix) {
        byte[] p = new byte[320];
        int at = 0;
        for (byte[] part : new byte[][]{prefix, a, b, suffix}) {
            System.arraycopy(part, 0, p, at, part.length);
            at += part.length;
        }
        p[at] = (byte) 0x80;
        long bits = (long) at * 8;
        for (int i = 0; i < 8; i++) p[312 + i] = (byte) (bits >>> (8 * i));
        return p;
    }

    /** The AES key that wraps ours: of the sender's SAP in {@code m3} and the receiver's. */
    static byte[] wrappingKey(byte[] receiverSap, byte[] m3) {
        byte[] material = padded(KDF_PREFIX, decryptMessage(m3), receiverSap, KDF_SUFFIX);
        int[] state = wordsLe(SESSION_KEY0);
        for (int off = 0; off < material.length; off += 64) {
            int[] modified = md5Compress(state, material, off, KDF);
            int[] hashed = wordsLe(sapHash(material, off));
            for (int i = 0; i < 4; i++) state[i] = modified[i] + hashed[i];
        }
        return bytesBe(state);
    }

    /** The 72-byte {@code ekey} of {@code raw}: header, {@code mask}, length 16, HMAC-SHA1, AES(raw ^ mask). */
    static byte[] wrapKey(byte[] receiverSap, byte[] m3, byte[] raw, byte[] mask) throws IOException {
        if (raw.length != 16 || mask.length != 16) throw new IOException("a key or mask not of 16 bytes");
        record(m3, 3, 152, "m3");
        checkMode(m3[12] & 0xff);
        byte[] ekey = new byte[72];
        System.arraycopy(EKEY_HEADER, 0, ekey, 0, 16);
        System.arraycopy(mask, 0, ekey, 16, 16);
        putBe32(ekey, 32, 16);
        byte[] masked = new byte[16];
        for (int i = 0; i < 16; i++) masked[i] = (byte) (raw[i] ^ mask[i]);
        System.arraycopy(aesEncrypt(wrappingKey(receiverSap, m3), masked), 0, ekey, 56, 16);
        byte[] tag = hmacSha1(descriptor(decryptMessage(m3), receiverSap), Arrays.copyOf(ekey, 36), raw);
        System.arraycopy(tag, 0, ekey, 36, 20);
        return ekey;
    }

    static byte[] hmacSha1(byte[] key, byte[]... parts) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(key, "HmacSHA1"));
            for (byte[] p : parts) mac.update(p);
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------- the SAP exchange: a white-box network over both SAPs ----------

    private static int substitute(FairPlayTables.L l, int v) {
        return (SUBSTITUTION_BASES[l.base][(v ^ l.in) & 0xff] ^ l.out) & 0xff;
    }

    private static int mix(FairPlayTables.L l, int v) {
        return (MIX_BASES[l.base][(v ^ l.in) & 0xff] ^ l.out) & 0xff;
    }

    /** The 20-byte value of both SAPs (the m3 SAP first): the HMAC key of {@code ekey}, the seed of the exchange. */
    static byte[] descriptor(byte[] m3Sap, byte[] m2Sap) {
        byte[] p = padded(DESCRIPTOR_PREFIX, m3Sap, m2Sap, DESCRIPTOR_SUFFIX);
        int[] state = wordsLe(SESSION_KEY0);
        int[] firstFinal = new int[4];
        int blocks = p.length / 64;
        for (int n = 0; n < blocks; n++) {
            int off = n * 64;
            int[] add = wordsLe(sapHash(p, off));
            for (int i = 0; i < 4; i++) state[i] += add[i];
            state = md5Compress(state, p, off, CYCLE);
            if (n == blocks - 1) {
                firstFinal = state;
                state = md5Compress(state, p, off, CYCLE);
            }
        }
        byte[] out = new byte[20];
        putBe32(out, 0, firstFinal[0]);
        System.arraycopy(bytesBe(state), 0, out, 4, 16);
        return out;
    }

    private static final int[] MASK_STATE = {0x1d4a4587, 0x92f39fcc, 0x1d87d836, 0xcdc86697};
    private static final byte[] MASK_SUFFIX = FairPlayTables.bytes("57d8eecbdefbcf591c27a2cfbeb089");
    private static final int[] DIGEST32_STATE = {0xb9f3dcdc, 0xfbdc740b, 0x60f77f86, 0x51907216};

    private static byte[][] masks(byte[] seed) {
        byte[][] out = new byte[9][];
        for (int i = 0; i < 9; i++) {
            byte[] block = new byte[64];
            System.arraycopy(seed, 0, block, 0, 20);
            block[20] = (byte) i;
            System.arraycopy(MASK_SUFFIX, 0, block, 21, 15);
            block[36] = (byte) 0x80;
            putLe32(block, 56, 0x320);
            out[i] = bytesBe(md5Compress(MASK_STATE, block, 0, SWAP));
        }
        return out;
    }

    private static byte[] digest32(byte[] left, byte[] right) {
        byte[] block = new byte[64];
        System.arraycopy(left, 0, block, 0, 16);
        System.arraycopy(right, 0, block, 16, 16);
        block[32] = (byte) 0x80;
        putLe32(block, 56, 0x100);
        return bytesBe(md5Compress(DIGEST32_STATE, block, 0, SWAP));
    }

    private static void networkMix(FairPlayTables.Network t, byte[] state, int[] sub) {
        for (int word = 0; word < 4; word++) {
            int o = word * 4;
            for (int out = 0; out < 4; out++) {
                int acc = 0;
                for (int inp = 0; inp < 4; inp++) acc ^= mix(t.mix[inp][out], sub[o + inp]);
                state[o + out] = (byte) acc;
            }
        }
    }

    private static byte[] firstNetwork(byte[][] masks) {
        byte[] state = FIXED_BLOCK.clone();
        xor16(state, FIRST_INPUT_MASK);
        for (int bank = 0; bank < 9; bank++) {
            int[] sub = new int[16];
            for (int out = 0; out < 16; out++) {
                int inp = FIRST_POSITIONS[out];
                sub[out] = substitute(FIRST_TABLES.round[bank][inp], state[inp] & 0xff);
            }
            networkMix(FIRST_TABLES, state, sub);
            xor16(state, masks[bank]);
        }
        byte[] r = new byte[16];
        for (int out = 0; out < 16; out++) {
            int inp = FIRST_POSITIONS[out];
            r[out] = (byte) substitute(FIRST_TABLES.last[inp], state[inp] & 0xff);
        }
        return r;
    }

    private static byte[] secondNetwork(byte[] in, byte[][] masks) {
        byte[] state = in.clone();
        for (int bank = 8; bank >= 0; bank--) {
            int[] sub = new int[16];
            for (int out = 0; out < 16; out++) {
                int inp = SECOND_POSITIONS[out];
                sub[out] = substitute(SECOND_TABLES.round[bank][out], state[inp] & 0xff) ^ (masks[bank][out] & 0xff);
            }
            networkMix(SECOND_TABLES, state, sub);
        }
        byte[] r = new byte[16];
        for (int out = 0; out < 16; out++) {
            int inp = SECOND_POSITIONS[out];
            r[out] = (byte) (substitute(SECOND_TABLES.last[out], state[inp] & 0xff) ^ SECOND_OUTPUT_MASK[out]);
        }
        return r;
    }

    /** The exchange value at the end of m3 (and all of m4's payload). */
    static byte[] exchange(byte[] m3Sap, byte[] m2Sap) {
        byte[][] masks = masks(descriptor(m3Sap, m2Sap));
        byte[] intermediate = firstNetwork(masks);
        byte[] left = digest32(intermediate, FIXED_BLOCK);
        byte[] white = secondNetwork(left, masks);
        byte[] digest = digest32(left, white);
        byte[] out = new byte[20];
        System.arraycopy(white, 0, out, 0, 4);
        System.arraycopy(digest, 0, out, 4, 16);
        return out;
    }

    /** Checks an {@code FPLY} record of {@code kind} with a payload of {@code len} bytes. */
    static void record(byte[] r, int kind, int len, String what) throws IOException {
        if (r.length != 12 + len) {
            throw new IOException(what + ": " + r.length + " bytes, not " + (12 + len));
        }
        if (r[0] != 'F' || r[1] != 'P' || r[2] != 'L' || r[3] != 'Y') throw new IOException(what + ": no FPLY");
        if (r[4] != 3 || r[5] != 1 || r[6] != kind || r[7] != 0) {
            throw new IOException(String.format("%s: version or type %02x %02x %02x %02x",
                    what, r[4] & 0xff, r[5] & 0xff, r[6] & 0xff, r[7] & 0xff));
        }
        if (be32(r, 8) != len) throw new IOException(what + ": a wrong length inside");
    }

    static byte[] newRecord(int kind, int len) {
        byte[] r = new byte[12 + len];
        r[0] = 'F';
        r[1] = 'P';
        r[2] = 'L';
        r[3] = 'Y';
        r[4] = 3;
        r[5] = 1;
        r[6] = (byte) kind;
        putBe32(r, 8, len);
        return r;
    }

    /** One FairPlay SAP handshake, the sender's end: our SAP (00 01 and 126 random bytes) from m1 to the key's wrapping. */
    static final class Sap {
        final byte[] local = new byte[128];
        /** The receiver's SAP, from m2. */
        byte[] remote = new byte[128];
        /** The m3 we sent. */
        byte[] m3;

        Sap() {
            this(Hap.random(126));
        }

        /** {@code entropy}: the 126 bytes after our SAP's 00 01 (fixed by the tests). */
        Sap(byte[] entropy) {
            if (entropy.length != 126) throw new IllegalArgumentException("126 bytes of entropy");
            local[1] = 1;
            System.arraycopy(entropy, 0, local, 2, 126);
        }

        /** {@code FPLY 03 01 01 00, 4, 02 00 03 bb}: every capability; the receiver picks the mode in m2. */
        byte[] m1() {
            byte[] m1 = newRecord(1, 4);
            System.arraycopy(M1_PAYLOAD, 0, m1, 12, 4);
            return m1;
        }

        /** m3 for the receiver's m2: our SAP in its mode, and the exchange value. */
        byte[] m3(byte[] m2) throws IOException {
            record(m2, 2, 130, "m2");
            if (m2[12] != 2) throw new IOException("m2: marker " + (m2[12] & 0xff));
            int mode = m2[13] & 0xff;
            byte[] theirs = decryptBody(mode, m2, 14);
            byte[] m3 = newRecord(3, 152);
            m3[12] = (byte) mode;
            System.arraycopy(M3_LABEL, 0, m3, 13, 3);
            System.arraycopy(encryptMessage(mode, local), 0, m3, 16, 128);
            System.arraycopy(exchange(local, theirs), 0, m3, 144, 20);
            remote = theirs;
            this.m3 = m3.clone();
            return m3;
        }

        /** m4 repeats m3's exchange value. */
        void m4(byte[] m4) throws IOException {
            if (m3 == null) throw new IOException("m4 before m3");
            record(m4, 4, 20, "m4");
            if (!MessageDigest.isEqual(Arrays.copyOfRange(m4, 12, 32), Arrays.copyOfRange(m3, 144, 164))) {
                throw new IOException("m4 does not confirm m3");
            }
        }

        /** {@code ekey} (72 bytes) of our stream key {@code raw} (16), with a random mask. */
        byte[] wrap(byte[] raw) throws IOException {
            return wrapWith(raw, Hap.random(16));
        }

        byte[] wrapWith(byte[] raw, byte[] mask) throws IOException {
            if (m3 == null) throw new IOException("the key before m3");
            return wrapKey(remote, m3, raw, mask);
        }
    }

    /**
     * The key the receiver plays with: ours as {@code ekey} wraps it, or (after the raw pair-verify) SHA-512 of it and
     * the pairing's X25519 secret, first 16 bytes.
     */
    static byte[] streamKey(byte[] raw, byte[] secretOrNull) {
        if (secretOrNull == null || secretOrNull.length == 0) return raw.clone();
        return sha512_16(raw, secretOrNull);
    }

    /** SHA-512 of the parts, first 16 bytes. */
    static byte[] sha512_16(byte[]... parts) {
        MessageDigest d;
        try {
            d = MessageDigest.getInstance("SHA-512");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        for (byte[] p : parts) d.update(p);
        return Arrays.copyOf(d.digest(), 16);
    }

    /** The picture's AES-CTR key and IV for stream {@code id} (an unsigned 64-bit number): {key, iv}. */
    static byte[][] videoKeys(byte[] key, long id) {
        String n = unsigned(id);
        return new byte[][]{
                sha512_16(("AirPlayStreamKey" + n).getBytes(StandardCharsets.US_ASCII), key),
                sha512_16(("AirPlayStreamIV" + n).getBytes(StandardCharsets.US_ASCII), key)};
    }

    /** {@code Long.toUnsignedString}, which Android has only from API 26. */
    static String unsigned(long v) {
        if (v >= 0) return Long.toString(v);
        long q = (v >>> 1) / 5;
        long r = v - q * 10;
        return Long.toString(q) + r;
    }

    // ---------- AES ----------

    private static Cipher aes(int mode, String transformation, byte[] key, byte[] iv) {
        try {
            Cipher c = Cipher.getInstance(transformation);
            SecretKeySpec k = new SecretKeySpec(key, "AES");
            if (iv == null) c.init(mode, k);
            else c.init(mode, k, new IvParameterSpec(iv));
            return c;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] aesEncrypt(byte[] key, byte[] block) {
        try {
            return aes(Cipher.ENCRYPT_MODE, "AES/ECB/NoPadding", key, null).doFinal(block, 0, 16);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] aesDecrypt(byte[] key, byte[] block) {
        try {
            return aes(Cipher.DECRYPT_MODE, "AES/ECB/NoPadding", key, null).doFinal(block, 0, 16);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * AES-128-CTR, the counter the whole 16-byte block big-endian (as Go's {@code cipher.NewCTR}): one keystream for
     * all that goes through it, as the receiver keeps one for the picture's frames. The keystream is made ahead in
     * runs of blocks (one AES call each).
     */
    static final class Ctr {
        private static final int RUN = 64 * 16;
        private final Cipher aes;
        private final byte[] counter;
        private final byte[] counters = new byte[RUN];
        private final byte[] stream = new byte[RUN];
        private int used = RUN;

        Ctr(byte[] key, byte[] iv) {
            if (key.length != 16 || iv.length != 16) throw new IllegalArgumentException("a 16-byte key and IV");
            aes = aes(Cipher.ENCRYPT_MODE, "AES/ECB/NoPadding", key, null);
            counter = iv.clone();
        }

        /** Encrypts (or decrypts) {@code len} bytes of {@code data} at {@code off} in place, going on from the last. */
        void apply(byte[] data, int off, int len) {
            for (int i = off, end = off + len; i < end; i++) {
                if (used == RUN) refill();
                data[i] ^= stream[used++];
            }
        }

        private void refill() {
            for (int at = 0; at < RUN; at += 16) {
                System.arraycopy(counter, 0, counters, at, 16);
                for (int i = 15; i >= 0; i--) {
                    if (++counter[i] != 0) break;
                }
            }
            try {
                aes.doFinal(counters, 0, RUN, stream, 0);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
            used = 0;
        }
    }

    /** AES-128-CBC of the whole 16-byte blocks of {@code data[off, off + len)} from {@code iv}, in place; the rest
     * stays as it is (a sound packet's). */
    static void cbcEncrypt(byte[] key, byte[] iv, byte[] data, int off, int len) {
        cbc(Cipher.ENCRYPT_MODE, key, iv, data, off, len);
    }

    /** The inverse of {@link #cbcEncrypt}: what a receiver does. */
    static void cbcDecrypt(byte[] key, byte[] iv, byte[] data, int off, int len) {
        cbc(Cipher.DECRYPT_MODE, key, iv, data, off, len);
    }

    private static void cbc(int mode, byte[] key, byte[] iv, byte[] data, int off, int len) {
        int whole = len & ~15;
        if (whole == 0) return;
        try {
            byte[] out = aes(mode, "AES/CBC/NoPadding", key, iv).doFinal(data, off, whole);
            System.arraycopy(out, 0, data, off, whole);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The receiver's end of {@code ekey}: the sender's key, its HMAC checked (for the fake receiver of the tests). */
    static byte[] unwrap(byte[] receiverSap, byte[] m3, byte[] ekey) throws IOException {
        if (ekey.length != 72 || !Arrays.equals(Arrays.copyOf(ekey, 16), EKEY_HEADER)
                || ekey[32] != 0 || ekey[33] != 0 || ekey[34] != 0 || ekey[35] != 16) {
            throw new IOException("an ekey of " + ekey.length + " bytes");
        }
        byte[] key = unwrapRaw(receiverSap, m3, ekey);
        byte[] tag = hmacSha1(descriptor(decryptMessage(m3), receiverSap), Arrays.copyOf(ekey, 36), key);
        if (!MessageDigest.isEqual(tag, Arrays.copyOfRange(ekey, 36, 56))) throw new IOException("ekey's HMAC is wrong");
        return key;
    }

    /** The key in {@code ekey} without checking its HMAC (doubletake's {@code unwrapFairPlayKeyForTest}). */
    static byte[] unwrapRaw(byte[] receiverSap, byte[] m3, byte[] ekey) {
        byte[] key = aesDecrypt(wrappingKey(receiverSap, m3), Arrays.copyOfRange(ekey, 56, 72));
        for (int i = 0; i < 16; i++) key[i] ^= ekey[16 + i];
        return key;
    }

    // ---------- the raw pairing of Apple's older AirPlay ----------

    /**
     * Pair-verify of Apple's older AirPlay (an Apple TV 3, a projector's receiver; feature 27), luch-linux hap.rs
     * {@code raw}: no TLV8 and no sealed connection after it. An X25519 exchange whose Ed25519 signatures go under
     * AES-128-CTR, its key and IV SHA-512("Pair-Verify-AES-Key" || secret) and SHA-512("Pair-Verify-AES-IV" || secret),
     * first 16 bytes. The RTSP stays plain; the X25519 secret only keys the stream ({@link #streamKey}). One use.
     */
    static final class RawVerify {
        private final byte[] priv, pub, seed;

        /** {@code seed}: our Ed25519 seed; {@code priv}: this session's X25519 key (given by the tests). */
        RawVerify(byte[] seed, byte[] priv) {
            this.seed = seed.clone();
            this.priv = priv.clone();
            pub = Hap.x25519Public(this.priv);
        }

        static RawVerify start(byte[] seed) {
            return new RawVerify(seed, Hap.random(32));
        }

        static Ctr cipher(byte[] shared) {
            return new Ctr(sha512_16(ascii("Pair-Verify-AES-Key"), shared), sha512_16(ascii("Pair-Verify-AES-IV"), shared));
        }

        /** The first message (68 bytes): flags 1, our X25519 key, our Ed25519 key. */
        byte[] m1() {
            return Hap.concat(new byte[]{1, 0, 0, 0}, pub, Hap.seedPublic(seed));
        }

        /**
         * From the device's answer (its X25519 key, its signature encrypted), checked against {@code theirKey} (the
         * Ed25519 key its pair-setup gave): {our proof (68 bytes), the X25519 secret}.
         */
        byte[][] m3(byte[] m2, byte[] theirKey) throws IOException {
            if (m2.length != 96) throw new IOException("its pair-verify answer is " + m2.length + " bytes, not 96");
            byte[] theirs = Arrays.copyOf(m2, 32);
            byte[] shared = Hap.x25519(priv, theirs);
            Ctr c = cipher(shared);
            byte[] sig = Arrays.copyOfRange(m2, 32, 96);
            c.apply(sig, 0, sig.length);
            if (!Hap.verifySignature(theirKey, sig, theirs, pub)) {
                throw new IOException("the device's pair-verify signature does not match its key");
            }
            byte[] ours = Hap.sign(seed, pub, theirs);
            // The keystream goes on after the device's 64 bytes.
            c.apply(ours, 0, ours.length);
            return new byte[][]{Hap.concat(new byte[]{0, 0, 0, 0}, ours), shared};
        }

        private static byte[] ascii(String s) {
            return s.getBytes(StandardCharsets.US_ASCII);
        }
    }
}
