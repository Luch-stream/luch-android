// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import org.junit.Test;

/**
 * {@link AirPlayStill} against luch-linux's airplay/still.rs: its tests' vectors, and SHA-256s of what the Rust code
 * makes of the same inputs (computed from still.rs at release 0.8.0).
 */
public class AirPlayStillTest {
    private static String sha256(byte[] b) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(b);
        StringBuilder s = new StringBuilder();
        for (byte x : d) s.append(String.format("%02x", x & 0xff));
        return s.toString();
    }

    private static byte[] bytes(int... v) {
        byte[] b = new byte[v.length];
        for (int i = 0; i < v.length; i++) b[i] = (byte) v[i];
        return b;
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int k = 0; k < needle.length; k++) {
                if (hay[i + k] != needle[k]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static int[] types(byte[] au) {
        List<byte[]> units = AirPlayStill.nalUnits(au);
        int[] t = new int[units.size()];
        for (int i = 0; i < t.length; i++) t[i] = units.get(i)[0] & 0x1f;
        return t;
    }

    /** still.rs's 40x24 test picture: a ramp of luma, grey chroma. */
    private static AirPlayStill.I420 ramp() {
        AirPlayStill.I420 img = AirPlayStill.I420.filled(40, 24, 16, 128, 128);
        for (int i = 0; i < 40 * 24; i++) img.data[i] = (byte) (i % 200 + 20);
        return img;
    }

    @Test
    public void anIPcmPictureCarriesEverySample() throws Exception {
        // 40x24: three macroblocks across, two down, cropped to the picture.
        AirPlayStill.I420 img = ramp();
        byte[] au = AirPlayStill.pcmIdr(img, 1);
        List<byte[]> units = AirPlayStill.nalUnits(au);
        assertEquals(3, units.size());
        assertEquals(0x67, units.get(0)[0] & 0xff);
        assertEquals(0x68, units.get(1)[0] & 0xff);
        assertEquals(0x65, units.get(2)[0] & 0xff);
        byte[] sps = units.get(0);
        assertArrayEquals(bytes(66, 0xc0, 42), Arrays.copyOfRange(sps, 1, 4));
        // The slice: no 00 00 0x left unescaped, and its size the samples' (384 a macroblock) plus a little.
        byte[] slice = units.get(2);
        for (int i = 0; i + 3 <= slice.length; i++) {
            assertFalse("at " + i, slice[i] == 0 && slice[i + 1] == 0 && (slice[i + 2] & 0xff) <= 2);
        }
        assertTrue("" + slice.length, slice.length >= 6 * 384 && slice.length < 6 * 384 + 200);
        // The first macroblock's luma follows its header: row 0 of the picture, then row 1.
        byte[] row0 = Arrays.copyOfRange(img.data, 0, 16);
        int at = indexOf(slice, row0);
        assertTrue("the first row", at >= 0);
        assertArrayEquals(Arrays.copyOfRange(img.data, 40, 56), Arrays.copyOfRange(slice, at + 16, at + 32));
        // Its id put in again, as for an encoder's IDR: 1 becomes 2 (3 bits each), the same picture.
        AirPlayStill.Renumbered same = AirPlayStill.withIdrPicId(au, 1);
        assertArrayEquals(au, same.au);
        assertEquals(1, same.was);
        byte[] two = AirPlayStill.withIdrPicId(au, AirPlayStill.otherIdrPicId(1)).au;
        assertEquals(2, AirPlayStill.idrPicId(two));
        assertEquals(au.length, two.length);
        // 0 becomes 15, a byte longer.
        byte[] zero = AirPlayStill.pcmIdr(img, 0);
        assertEquals(15, AirPlayStill.otherIdrPicId(0));
        AirPlayStill.Renumbered fifteen = AirPlayStill.withIdrPicId(zero, 15);
        assertEquals(0, fifteen.was);
        assertEquals(zero.length + 1, fifteen.au.length);
        assertEquals(15, AirPlayStill.idrPicId(fifteen.au));
        // Turning to another IDR changes its id, nothing else of the picture.
        assertFalse(Arrays.equals(zero, au));
        assertEquals(au.length, zero.length);
        // Byte for byte what still.rs makes of them.
        assertEquals("66c71401ed9f963dd9142afc6f4b2d4c422820b9995d4fa33b77316876addc5c", sha256(au));
        assertEquals("4173c245ea5dc991e11909aa3dea249d28cabef077ed61d9509b75747e684fe2", sha256(zero));
        assertEquals("7d8630272efb0c44fb646e61782f3fd35c01a1fde1a7408165c6176aebe0f012", sha256(two));
        assertEquals("3022e267f9e6f05a265cb55c81691a940e4b813ec9be023e11f30bd4de2c8bb1", sha256(fifteen.au));
        assertEquals(2344, au.length);
    }

    @Test
    public void pcmPicturesOfOtherSizesAreStillRsBytes() throws Exception {
        // 64x64 grey: whole macroblocks, no cropping (still.rs's Coder::best test picture).
        byte[] grey = AirPlayStill.pcmIdr(AirPlayStill.I420.filled(64, 64, 128, 128, 128), 0);
        assertEquals(6203, grey.length);
        assertEquals("a48bc529a7ee091b11f36d817102e9b72d1802aa176836a423427bcd17a85e3d", sha256(grey));
        // 30x18: cropped both ways, padded by the last row and column; zeros made 1.
        AirPlayStill.I420 odd = AirPlayStill.I420.filled(30, 18, 0, 255, 3);
        for (int i = 0; i < odd.data.length; i++) odd.data[i] = (byte) (i * 7 % 256);
        byte[] au = AirPlayStill.pcmIdr(odd, 5);
        assertEquals(1573, au.length);
        assertEquals("6db7e48a4b7edb2c3b6c6229c606db254e16650fe6786adbffadb16bf0d44463", sha256(au));
        assertEquals(5, AirPlayStill.idrPicId(au));
    }

    @Test
    public void edgePaddingRepeatsTheLastRowAndColumn() {
        AirPlayStill.I420 img = AirPlayStill.I420.filled(4, 2, 0, 0, 0);
        for (int i = 0; i < img.data.length; i++) img.data[i] = (byte) (200 + i);
        assertEquals(200 + 3, img.at(0, 9, 0));
        assertEquals(200 + 7, img.at(0, 9, 9));
        assertEquals(200 + 4, img.at(0, 0, 5));
        assertEquals(200 + 8 + 1, img.at(1, 5, 5)); // U is 2x1
        assertEquals(200 + 10 + 1, img.at(2, 5, 5)); // V after it
        assertEquals(200 + 8, img.at(1, 0, 0));
    }

    /** still.rs's 1080p slide: white, lines of large dark "text", a gradient box. */
    private static AirPlayStill.I420 slide() {
        int w = 1920, h = 1080;
        AirPlayStill.I420 img = AirPlayStill.I420.filled(w, h, 235, 128, 128);
        int[] seed = {7};
        int[][] lines = {{80, 96}, {260, 56}, {360, 56}, {460, 56}, {560, 56}, {660, 56}};
        for (int[] line : lines) {
            int top = line[0], size = line[1];
            int x = 120;
            while (x < 1300) {
                int glyph = size * 6 / 10;
                for (int k = 0; k < 3; k++) {
                    int sx, sy, sw, sh;
                    if (rnd(seed, 2) == 0) {
                        sx = x + rnd(seed, glyph - 8);
                        sy = top;
                        sw = 8 + size / 14;
                        sh = size;
                    } else {
                        sx = x;
                        sy = top + rnd(seed, size - 8);
                        sw = glyph;
                        sh = 8 + size / 14;
                    }
                    for (int y = sy; y < Math.min(sy + sh, h); y++) {
                        for (int xx = sx; xx < Math.min(sx + sw, w); xx++) img.data[y * w + xx] = 30;
                    }
                }
                x += glyph + 10 + (rnd(seed, 6) == 0 ? size / 2 : 0);
            }
        }
        for (int y = 300; y < 900; y++) {
            for (int x = 1400; x < 1800; x++) img.data[y * w + x] = (byte) (16 + (x - 1400) / 2 + (y - 300) / 10);
        }
        return img;
    }

    private static int rnd(int[] seed, int n) {
        seed[0] = seed[0] * 1103515245 + 12345;
        return (seed[0] >>> 16) % n;
    }

    @Test
    public void aStillIsTwoIdrsOfTheirOwn() throws Exception {
        AirPlayStill.I420 img = slide();
        assertEquals("9d25c228120ca9192cbd832f528741a48f92675ddc5911fe77631450d66c9779", sha256(img.data));
        byte[][] pics = AirPlayStill.pcmPair(img);
        for (byte[] au : pics) {
            int[] t = types(au);
            assertArrayEquals(new int[] {7, 8, 5}, t);
            assertEquals(3149790, au.length);
        }
        assertEquals("d81fe55a1fb88bbb815a1d1ded7b200575e9ebed8183653b57712995d429ba2f", sha256(pics[0]));
        assertEquals("6abc1267e9a1026a131f93454d5899e8f9db6a50140389c156b104fac9bbbadd", sha256(pics[1]));
        assertEquals(0, AirPlayStill.idrPicId(pics[0]));
        assertEquals(1, AirPlayStill.idrPicId(pics[1]));
        // As an encoder's: the second of its pair is id 15, a byte longer, the rest the same.
        byte[][] p = AirPlayStill.pair(pics[0]);
        assertSame(pics[0], p[0]);
        assertEquals(15, AirPlayStill.idrPicId(p[1]));
        assertEquals(pics[0].length + 1, p[1].length);
    }

    // libx264's IDRs (ffmpeg testsrc, one frame, SEI taken out): High 64x64 CABAC and Constrained Baseline 48x32,
    // three-byte start code before the slice.
    private static final String X264_HIGH =
            "AAAAAWdkAAqs2UQmwEQAAAMABAAAAwAIPEiWWAAAAAFo6+ESyLAAAAFliIQA/+SAQTPr/4RsA1mwZOLF4DDatcqQMQS0zqB6c0Yx"
                    + "twxZYkzo8zHlFSqq1zePYhRxjFNxXm80v8zCFXGFwHxmw2I9wiaeN4iDBu6k+PY0uqjiH6JknWC1kOLkjAkER2v9sF+faI79ELFh"
                    + "cNiJIn+jbWUjYWed5DOWKqitZKp0G+mxYVsESwR0dx37XSQswlRtAKuMUdurJPPg3Njzo7AcES299nothyfmryTrV3p2CzikK7vA"
                    + "ooAvP6cbnGu6jPqqUwAwpqvl0/dkw5R50th12/30H6Da1EN1R8hzfZplPKG62+1zxSQOCE6wXLWEVvPqX2v3hxOy/SmWKZhhPMq9"
                    + "Dhg4BGa8eTasOXqP6hmC1KopRH52hH28HGHL6yFjFB4fgMYHjUbVAtOovFPTmN1nY0VIm7U25psFRGz39dn2PvVqSR4nhEhHs6PB"
                    + "9mO35AXu61A1qN8/HQpxY2fqdWMvnngDTy2UmWdSU1/lMnexwlmqb7wgMgUMyuWHjfV/zXagkxJvN+6GFdLek9bDwar8rJz0ddLn"
                    + "PZSvP7uYt/zMUGIZmHcV2NMa6toAkTU1gcmlGu4eZIJ9uj0HXjiiM0sx43uMz91NWZ1LLKkCkfuSNIvf2vuy8YsuzQYb3lzqc+6N"
                    + "zgjsi5sReH8P5AiIIX6/Vn6VBc8BEZ9hnIDUnLrOsp1ngVEfKn+Hh7e4RZ4KdBXTcAfXBaG4IiW5FscwWEbOZVlzyCRJTiWua2La"
                    + "lxx5whRQZidxjllPO7HvBaAhZIWOtBeUQ8ef82KnhTory8vcBdt2Wuu2AMROM7Zp2mrVX0FS4ABwQEOyDHTY87v/EoimA4Ttig5t"
                    + "1b+lPVbYf3qx0ts8emQjfWkgQeWzOdrgcBKCDiPHHTQtbCElld0yqjAkSH2bwN+Mz96BGWt/fP0dreK9vwBre8OFlmBDqP4VLo/W"
                    + "l4jUByDOcsMu24kJTBbMVnSoLSzbnBpMwXAi/+j11487Aa+43IXYoY6ETybIhl1mC3efbeIe1Bk=";
    private static final String X264_BASE =
            "AAAAAWdCwArZDWwEQAAAAwBAAAADAIPEiZIAAAABaMuBEsgAAAFliIQ/8NytAg42KAAID8DkAwiCAUuNkJXTV4AevPIsgMUo/XUY"
                    + "1QAPbPi2/hRPvBwJbAVyUnLf5v++GAIBQqFAAJ8AMKjrIyJ+PlBTcEJDuFwbAAE024iDG+8J4Pn/0QgMwVJYuQAQ4i4IAAWAAEAl"
                    + "jh//hqQIBB0E8UAAQPoHEAgqDg4AAg6AACBjBwAgACCXITHcDpDuB0x3A6Q7hABDCLgcAhxFwOAQwi4HAIcRc/p8A47gAXqcgrrg"
                    + "iW798ggGAiDACZTrgq0pTf4HtYacR7iWTJ6vf8DhAOAICIAbgACCcAhDKHmCxXRVFpHC4NghMdwAJ7sjAnAnmNLAvrg2tILfk81I"
                    + "gABYAAQCWCACGEXP/DAVJj/AARsI7bcrMjk7g0BAAyAQBBOA6G8w0h78bjQDBFuYH3B4XA1WpTIm9+8MiIHlggAEABnAJCAAMgOI"
                    + "exqWARBHGClAhNNNiGDZhlRgAqrMYopCulxwGIDy/ncgzDwBC/4BgAKw7EvE+Ag2zkCHXaekgYBOgHAgvAUG0GdwMOggJx4Hkr9B"
                    + "AACBAUAAQCUBAEARIe7VstoJgIAVI4ncAMACXU7e1qQ1O4g/o4HGxM5gvEizn9IcQewhwAKbIScpTmZl//+DB18HG+fMAPpb3oWd"
                    + "W/YExD5oFMQruJ2t8CAALgBzgYEErkWy8Igm3Ahw6yDcLJcDA8DMEP+0hf8lwY/gVX4govHyhUdA";

    private static void anEncodersIdr(String b64, int len, String otherSha) throws Exception {
        byte[] a = Base64.getDecoder().decode(b64);
        assertEquals(len, a.length);
        assertEquals(0, AirPlayStill.idrPicId(a));
        byte[] sps = AirPlayStill.nalUnits(a).get(0);
        AirPlayStill.SpsFields f = AirPlayStill.spsFields(AirPlayStill.unescape(sps));
        assertEquals(4, f.log2FrameNum);
        assertFalse(f.separateColourPlane);
        assertTrue(f.frameMbsOnly);
        byte[][] p = AirPlayStill.pair(a);
        assertSame(a, p[0]);
        assertEquals(15, AirPlayStill.idrPicId(p[1]));
        // One byte for the id, one for the four-byte start code the slice gets.
        assertEquals(len + 2, p[1].length);
        assertEquals(otherSha, sha256(p[1]));
        // Only ids whose code is 1 bit, 9, 17.. long take 0's place.
        for (long id : new long[] {1, 2, 3, 6, 7}) assertNull("" + id, AirPlayStill.withIdrPicId(a, id));
        for (long id : new long[] {15, 16}) {
            AirPlayStill.Renumbered r = AirPlayStill.withIdrPicId(a, id);
            assertEquals(0, r.was);
            assertEquals(len + 2, r.au.length);
            assertEquals(id, AirPlayStill.idrPicId(r.au));
        }
        // And back: 15 becomes 0, the bytes as they were but the start code.
        byte[] back = AirPlayStill.withIdrPicId(p[1], 0).au;
        assertEquals(len + 1, back.length);
        assertEquals(0, AirPlayStill.idrPicId(back));
    }

    @Test
    public void anEncodersIdrGetsAnotherIdAsStillRsGivesIt() throws Exception {
        anEncodersIdr(X264_HIGH, 806, "a5a1df2db6340aca755a650b7f5ee955954346197deb40c420181475921659b0");
        anEncodersIdr(X264_BASE, 582, "9cfbca4d6af130990c6e21c1f881fbc611d28b97cc012a4a8c04dae938a185eb");
    }

    @Test
    public void whatIsNotAnIdrReadHereIsNull() {
        assertEquals(-1, AirPlayStill.idrPicId(new byte[0]));
        assertNull(AirPlayStill.pair(new byte[] {0, 0, 0, 1, 0x67}));
        byte[] au = AirPlayStill.pcmIdr(ramp(), 0);
        // No SPS: not read.
        List<byte[]> units = AirPlayStill.nalUnits(au);
        ByteArrayOutputStream noSps = new ByteArrayOutputStream();
        for (byte[] u : units.subList(1, 3)) {
            noSps.write(0);
            noSps.write(0);
            noSps.write(1);
            noSps.write(u, 0, u.length);
        }
        assertNull(AirPlayStill.pair(noSps.toByteArray()));
        // An SPS with scaling lists (High, seq_scaling_matrix_present_flag 1): not parsed.
        AirPlayStill.Bits s = new AirPlayStill.Bits();
        s.u(0x67, 8);
        s.u(100, 8);
        s.u(0, 16);
        s.ue(0);
        s.ue(1);
        s.ue(0);
        s.ue(0);
        s.bit(false);
        s.bit(true);
        assertNull(AirPlayStill.spsFields(s.trailing()));
    }

    @Test
    public void otherIdsAndCodeLengthsAreStillRs() {
        long[][] other = {
            {0, 15}, {1, 2}, {2, 1}, {3, 4}, {6, 3}, {7, 8}, {14, 7}, {15, 0}, {16, 0}, {30, 0}, {31, 1}, {62, 1},
            {63, 3}, {254, 7}, {255, 0}
        };
        for (long[] o : other) assertEquals("" + o[0], o[1], AirPlayStill.otherIdrPicId(o[0]));
        long[][] lens = {{0, 1}, {1, 3}, {2, 3}, {3, 5}, {6, 5}, {7, 7}, {254, 15}, {255, 17}, {65534, 31},
            {0xfffffffeL, 63}};
        for (long[] l : lens) assertEquals("" + l[0], l[1], AirPlayStill.ueLen(l[0]));
    }

    @Test
    public void escapingAndUnescapingAreStillRs() {
        assertArrayEquals(
                bytes(0, 0, 1, 0, 0, 0, 0, 3, 0, 3, 0, 0, 0),
                AirPlayStill.unescape(bytes(0, 0, 3, 1, 0, 0, 3, 0, 0, 3, 3, 0, 3, 0, 0, 0, 3)));
        assertArrayEquals(
                bytes(0, 0, 0, 1, 0x65, 0, 0, 3, 0, 0, 3, 1, 0, 0, 3, 2, 0, 0, 3, 3, 0, 0, 4, 0, 0),
                AirPlayStill.nal(0x65, bytes(0, 0, 0, 0, 1, 0, 0, 2, 0, 0, 3, 0, 0, 4, 0, 0)));
    }

    @Test
    public void bitsAndTheReaderAgree() {
        AirPlayStill.Bits w = new AirPlayStill.Bits();
        long[] vs = {0, 1, 2, 3, 7, 8, 254, 255, 65535, 0xfffffffeL, 0xffffffffL};
        for (long v : vs) w.ue(v);
        w.se(-3);
        w.se(3);
        w.se(0);
        w.u(0x5a, 8);
        byte[] b = w.trailing();
        AirPlayStill.Read r = new AirPlayStill.Read(b, 0);
        for (long v : vs) {
            if (v == 0xffffffffL) {
                // 32 leading zeros: more than the reader takes (as still.rs's).
                assertEquals(-1, r.ue());
                return;
            }
            assertEquals(v, r.ue());
        }
    }

    @Test
    public void seWritesAsH264Says() {
        AirPlayStill.Bits w = new AirPlayStill.Bits();
        w.se(1); // 010
        w.se(-1); // 011
        w.se(2); // 00100
        assertArrayEquals(bytes(0x4c, 0x90), w.trailing()); // 010 011 00 | 100, then the trailing 1, 000
    }

    @Test
    public void theTwoIdrsTakeTurnsAlsoAcrossPictures() {
        byte[] a0 = {0}, a1 = {1}, b0 = {2}, b1 = {3};
        AirPlayStill.Turns t = new AirPlayStill.Turns(new byte[][] {a0, a1});
        assertSame(a1, t.next());
        assertSame(a0, t.next());
        assertSame(a1, t.next());
        t.show(new byte[][] {b0, b1});
        assertSame(b0, t.next());
        assertSame(b1, t.next());
    }

    @Test
    public void nalUnitsAreSplitAsScreenRsSplitsThem() {
        List<byte[]> u = AirPlayStill.nalUnits(bytes(0, 0, 0, 1, 0x67, 1, 0, 0, 1, 0x68, 2, 0, 0, 0, 0, 1, 0x65, 0, 0));
        assertEquals(3, u.size());
        assertArrayEquals(bytes(0x67, 1), u.get(0));
        assertArrayEquals(bytes(0x68, 2), u.get(1));
        assertArrayEquals(bytes(0x65), u.get(2));
    }

    /** A JPEG's start with an APP1 Exif segment, big- or little-endian, with Orientation (0x0112) {@code o}. */
    private static byte[] jpeg(boolean le, int o) {
        ByteArrayOutputStream tiff = new ByteArrayOutputStream();
        tiff.write(le ? 'I' : 'M');
        tiff.write(le ? 'I' : 'M');
        w16(tiff, le, 42);
        w32(tiff, le, 8);
        w16(tiff, le, 2);
        int[][] entries = {{0x010f, 0}, {0x0112, o}};
        for (int[] e : entries) {
            w16(tiff, le, e[0]);
            w16(tiff, le, 3);
            w32(tiff, le, 1);
            w16(tiff, le, e[1]);
            tiff.write(0);
            tiff.write(0);
        }
        w32(tiff, le, 0);
        byte[] t = tiff.toByteArray();
        ByteArrayOutputStream j = new ByteArrayOutputStream();
        j.write(bytes(0xff, 0xd8, 0xff, 0xe0, 0, 4, 0, 0, 0xff, 0xe1), 0, 10);
        int segLen = 6 + t.length + 2;
        j.write(segLen >> 8);
        j.write(segLen & 0xff);
        j.write(bytes('E', 'x', 'i', 'f', 0, 0), 0, 6);
        j.write(t, 0, t.length);
        j.write(bytes(0xff, 0xda, 0, 2), 0, 4);
        return j.toByteArray();
    }

    private static void w16(ByteArrayOutputStream o, boolean le, int v) {
        if (le) {
            o.write(v & 0xff);
            o.write(v >> 8 & 0xff);
        } else {
            o.write(v >> 8 & 0xff);
            o.write(v & 0xff);
        }
    }

    private static void w32(ByteArrayOutputStream o, boolean le, long v) {
        if (le) {
            w16(o, true, (int) (v & 0xffff));
            w16(o, true, (int) (v >> 16 & 0xffff));
        } else {
            w16(o, false, (int) (v >> 16 & 0xffff));
            w16(o, false, (int) (v & 0xffff));
        }
    }

    @Test
    public void photosAreTurnedUprightByTheirExifOrientation() {
        assertEquals(6, AirPlayStill.exifOrientation(jpeg(false, 6)));
        assertEquals(8, AirPlayStill.exifOrientation(jpeg(true, 8)));
        assertEquals(1, AirPlayStill.exifOrientation(bytes(0xff, 0xd8, 0xff, 0xda, 0, 2)));
        assertEquals(1, AirPlayStill.exifOrientation(bytes(0x89, 'P', 'N', 'G')));
        // Every orientation both ways; out of range (0, 9) and a cut-short file say none; `v as u8` as in Rust.
        for (int o = 1; o <= 8; o++) {
            assertEquals(o, AirPlayStill.exifOrientation(jpeg(true, o)));
            assertEquals(o, AirPlayStill.exifOrientation(jpeg(false, o)));
        }
        assertEquals(1, AirPlayStill.exifOrientation(jpeg(true, 0)));
        assertEquals(1, AirPlayStill.exifOrientation(jpeg(false, 9)));
        assertEquals(3, AirPlayStill.exifOrientation(jpeg(false, 0x0103)));
        byte[] j = jpeg(false, 6);
        assertEquals(1, AirPlayStill.exifOrientation(Arrays.copyOf(j, 30)));
        assertEquals(1, AirPlayStill.exifOrientation(new byte[0]));
        assertEquals(-1, AirPlayStill.tiffOrientation(bytes('X', 'X', 0, 0)));
    }
}
