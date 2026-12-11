// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.io.InputStream;

/**
 * A photo for a TV without Luch that shows it by link (DLNA): a JPEG made on the phone, upright, sRGB, baseline,
 * no larger than {@link #LONG}x{@link #SHORT} either way round, so the TV's own photo viewer can take it. An LG
 * webOS renderer showed black for a phone's original (a 50 MP or Ultra HDR JPEG with its gain map). Its DLNA profile
 * (JPEG_SM, JPEG_MED, JPEG_LRG) goes in the DIDL-Lite and in the HTTP answer alike. Plain Java, for the JVM tests;
 * the decoding and encoding are CastService's.
 */
final class PhotoFit {
    /** The long side and the short side at most: a 4K panel, whichever way the photo stands. */
    static final int LONG = 3840, SHORT = 2160;
    /** The profile of every JPEG made to fit: within 4096x4096, JPEG_LRG's bound (DLNA names it so in both places). */
    static final String FIT_PROFILE = "JPEG_LRG";
    /** The JPEG's quality: a photo, not a thumbnail. */
    static final int QUALITY = 90;

    private PhotoFit() {
    }

    /** {@code w}x{@code h} made to fit LONG x SHORT either way round, keeping its shape; never made bigger. */
    static int[] size(int w, int h) {
        w = Math.max(1, w);
        h = Math.max(1, h);
        int lng = Math.max(w, h), shrt = Math.min(w, h);
        double scale = Math.min(1.0, Math.min((double) LONG / lng, (double) SHORT / shrt));
        return new int[]{Math.max(1, (int) Math.round(w * scale)), Math.max(1, (int) Math.round(h * scale))};
    }

    /** The largest power of two a decoder may divide {@code w}x{@code h} by and stay at least {@code tw}x{@code th}. */
    static int sample(int w, int h, int tw, int th) {
        int s = 1;
        while (w / (s * 2) >= tw && h / (s * 2) >= th) s *= 2;
        return s;
    }

    /** DLNA's JPEG profile for a picture of this size (up to 640x480, 1024x768, 4096x4096); null beyond them all. */
    static String dlnaProfile(int w, int h) {
        int lng = Math.max(w, h), shrt = Math.min(w, h);
        if (lng <= 640 && shrt <= 480) return "JPEG_SM";
        if (lng <= 1024 && shrt <= 768) return "JPEG_MED";
        if (lng <= 4096 && shrt <= 4096) return "JPEG_LRG";
        return null;
    }

    /**
     * The DLNA words for a picture, the same in the DIDL-Lite's protocolInfo and in the HTTP answer's
     * {@code contentFeatures.dlna.org} (as luchd's cast::DLNA_PHOTO): interactive, no seeks; with {@code profile}
     * the JPEG's profile and CI=1 (made here), without it as before.
     */
    static String features(String profile) {
        if (profile == null) return ShareServer.DLNA_PHOTO;
        return "DLNA.ORG_PN=" + profile + ";DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=00D00000000000000000000000000000";
    }

    /** What a JPEG's header says: its size and whether it is baseline (SOF0/SOF1), not progressive. */
    static final class Info {
        final int width, height;
        final boolean baseline;

        Info(int width, int height, boolean baseline) {
            this.width = width;
            this.height = height;
            this.baseline = baseline;
        }
    }

    /** Reads the markers up to the first SOFn; null when it is not a JPEG or has none. */
    static Info info(InputStream in) throws IOException {
        if (in.read() != 0xFF || in.read() != 0xD8) return null;
        while (true) {
            int b = in.read();
            if (b < 0) return null;
            if (b != 0xFF) continue;
            int marker;
            do {
                marker = in.read();
            } while (marker == 0xFF);
            if (marker < 0 || marker == 0xD9 || marker == 0xDA) return null;
            if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) continue;   // no length
            int len = (in.read() << 8) | in.read();
            if (len < 2) return null;
            boolean sof = marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC;
            if (sof) {
                int p = in.read(), h1 = in.read(), h2 = in.read(), w1 = in.read(), w2 = in.read();
                if ((p | h1 | h2 | w1 | w2) < 0) return null;   // cut inside its size
                return new Info(w1 << 8 | w2, h1 << 8 | h2, marker == 0xC0 || marker == 0xC1);
            }
            for (long left = len - 2; left > 0; ) {
                long n = in.skip(left);
                if (n <= 0) {
                    if (in.read() < 0) return null;
                    n = 1;
                }
                left -= n;
            }
        }
    }

    /**
     * EXIF's turn in degrees clockwise (orientation 3, 6, 8: 180, 90, 270; the mirrored ones as their turn, unmirrored),
     * read from the APP1 before the picture's data: Android's ExifInterface reads a stream only from 7.0. 0 when it
     * says nothing, or this is no JPEG.
     */
    static int exifTurn(InputStream in) throws IOException {
        if (in.read() != 0xFF || in.read() != 0xD8) return 0;
        while (true) {
            int b = in.read();
            if (b != 0xFF) return 0;
            int marker = in.read();
            if (marker < 0 || marker == 0xDA || marker == 0xD9) return 0;
            int len = (in.read() << 8) | in.read();
            if (len < 2) return 0;
            byte[] seg = new byte[len - 2];
            for (int off = 0, n; off < seg.length; off += n) {
                n = in.read(seg, off, seg.length - off);
                if (n < 0) return 0;
            }
            if (marker != 0xE1 || seg.length < 14 || seg[0] != 'E' || seg[1] != 'x' || seg[2] != 'i' || seg[3] != 'f') continue;
            int t = 6;
            boolean be = seg[t] == 'M';
            if (!be && seg[t] != 'I') return 0;
            long ifd = t + u32(seg, t + 4, be);
            if (ifd < 0 || ifd + 2 > seg.length) return 0;
            int count = u16(seg, (int) ifd, be);
            for (int k = 0; k < count; k++) {
                int e = (int) ifd + 2 + 12 * k;
                if (e + 12 > seg.length) return 0;
                if (u16(seg, e, be) != 0x0112) continue;
                switch (u16(seg, e + 8, be)) {
                    case 3: case 4: return 180;
                    case 5: case 6: return 90;
                    case 7: case 8: return 270;
                    default: return 0;
                }
            }
            return 0;
        }
    }

    private static int u16(byte[] b, int at, boolean be) {
        int x = b[at] & 0xFF, y = b[at + 1] & 0xFF;
        return be ? x << 8 | y : y << 8 | x;
    }

    private static long u32(byte[] b, int at, boolean be) {
        return be ? (long) u16(b, at, true) << 16 | u16(b, at + 2, true)
                : (long) u16(b, at + 2, false) << 16 | u16(b, at, false);
    }
}
